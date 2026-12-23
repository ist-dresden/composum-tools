package com.composum.sling.usermgr;

import com.composum.sling.tools.AbstractToolsPlugin;
import com.composum.sling.tools.AccessRules;
import com.composum.sling.tools.Manager;
import com.composum.sling.tools.Result;
import com.composum.sling.tools.ToolsPlugin;
import com.composum.sling.tools.dto.Page;
import com.composum.sling.tools.dto.Widget;
import com.composum.sling.tools.template.Template;
import com.composum.sling.tools.template.TemplateBuilder;
import com.composum.sling.tools.template.TemplateContext;
import com.composum.sling.tools.template.TemplateContext.Values;
import com.composum.sling.usermgr.jcr.JcrAuthorizableOperations;
import com.composum.sling.usermgr.jcr.JcrAuthorizableTree;
import org.apache.commons.lang3.StringUtils;
import org.apache.jackrabbit.api.security.user.Authorizable;
import org.apache.jackrabbit.api.security.user.AuthorizableExistsException;
import org.apache.jackrabbit.api.security.user.Group;
import org.apache.jackrabbit.api.security.user.User;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.SlingHttpServletResponse;
import org.apache.sling.api.request.RequestPathInfo;
import org.apache.sling.api.resource.ResourceResolver;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.osgi.framework.BundleContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jcr.AccessDeniedException;
import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.nodetype.ConstraintViolationException;
import javax.servlet.http.HttpServletResponse;
import java.io.Reader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.composum.sling.tools.Common.HTML_TYPE;
import static com.composum.sling.tools.Common.REP_AUTHORIZABLE_FOLDER;
import static javax.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static javax.servlet.http.HttpServletResponse.SC_CONFLICT;
import static javax.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static javax.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static javax.servlet.http.HttpServletResponse.SC_NOT_FOUND;

/**
 * The User Manager: browses and manages Jackrabbit users, system users and groups under '/home'.
 * Unlike {@link com.composum.sling.packages.PackageManager}, there is exactly one backend
 * (Jackrabbit's own {@code UserManager}, via {@code ((JackrabbitSession) session).getUserManager()})
 * so this plugin carries none of the mode-abstraction machinery that the two-backend Package
 * Manager needs. Mutating operations (create/delete/enable/disable/password/profile/group
 * membership) are gated by {@link Config#writeEnabled()} and, further, by
 * {@link Config#writePrincipals()} (see {@link AbstractToolsPlugin#isPrincipal}), the same pattern
 * {@code PackageManager}/{@code Changes} use - actual enforcement otherwise relies entirely on the
 * JCR session's own ACLs.
 * <p>
 * <b>Tree</b> ({@link JcrAuthorizableTree}) - a three-root, alphabetically sorted, lazily-loaded
 * tree: 'Users' ('/home/users'), 'System' ('/home/users/system', a plain subfolder promoted to
 * its own root so a large '/home/users' isn't dominated by service accounts) and 'Groups'
 * ('/home/groups'), arbitrarily nested further via intermediate 'rep:AuthorizableFolder' paths.
 * Above it, a "Changes" dropdown (usermgr/toolbar.html, {@code UsersChangeMenu} in script.js) -
 * Create User/System User/Group (no selection needed) and Delete (the currently selected
 * authorizable, tracked the same way the Browser's own node-toolbar tracks its selection) - not
 * tied to the detail panel below it at all, which is why Delete lives here rather than as one of
 * the Principal tab's own actions (see {@link #actions}'s own comment).
 * <p>
 * <b>Detail panel</b> - the selected authorizable's details, visually modeled on the Browser's own
 * tab-row-plus-action-toolbar view header (but hardcoded for this plugin's own fixed, type-varying
 * tab set rather than reusing Browser's generic per-resource View plugin system): a <i>Principal</i>
 * tab (id/path/principal/type/status, plus any 'profile' properties - see
 * {@link JcrAuthorizableOperations#profileProperties}); <i>Groups</i> (every user/system-user) and/
 * or <i>Members</i> (every group) for the declared membership relations; and a lazily-loaded
 * <i>Affected Paths</i> tab (see {@link JcrAuthorizableOperations#affectedPaths}) - every ACL rule
 * affecting this authorizable's own principal or any group it (declaratively or transitively)
 * belongs to, as a Principal/Path/Rule table whose Principal and Path cells are themselves
 * navigable (to that principal's own detail view, or to the Browser at that path). An intermediate
 * folder node shows a plain, non-recursive list of its immediate children instead of any of this.
 * <p>
 * <b>Search</b> ({@link #query}) - a permanently visible, two-field bar (name pattern / affected-
 * path pattern, both accepting '*'/'?' wildcards) rendering the same Principal/Path/Rule table as
 * the Affected Paths tab; see that method's own Javadoc for exactly what each of its three modes
 * computes (name only, name-and-path as a genuine AND with no group inheritance, or path only
 * across every principal repository-wide).
 */
@Component(service = {ToolsPlugin.class, UserManager.class},
        configurationPolicy = ConfigurationPolicy.REQUIRE, immediate = true)
@Designate(ocd = UserManager.Config.class)
public class UserManager extends AbstractToolsPlugin {

    /** Default constructor. */
    public UserManager() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(UserManager.class);

    /** the default plugin key (also used as selector prefix of the plugin's links) */
    public static final String KEY = "users";
    /** the default plugin label */
    public static final String LABEL = "Users";
    /** the default plugin rank */
    public static final int RANK = 3000;

    private static final String DIALOGS_ROOT = "/sling/usermgr/dialogs/";

    /** the OSGi configuration of the User Manager */
    @ObjectClassDefinition(name = "Composum Tools User Manager")
    public @interface Config {

        /**
         * The plugin key.
         *
         * @return the key of the plugin
         */
        @AttributeDefinition()
        String key() default UserManager.KEY;

        /**
         * The plugin label.
         *
         * @return the label of the plugin
         */
        @AttributeDefinition()
        String label() default UserManager.LABEL;

        /**
         * The plugin rank.
         *
         * @return the rank of the plugin
         */
        @AttributeDefinition()
        int rank() default UserManager.RANK;

        /**
         * Whether the plugin is enabled.
         *
         * @return 'true' if the plugin is enabled
         */
        @AttributeDefinition()
        boolean enabled() default true;

        /**
         * Whether mutating operations are allowed at all.
         *
         * @return 'true' if mutating operations are allowed
         */
        @AttributeDefinition(name = "Write Enabled",
                description = "whether mutating operations (create/delete/enable/disable/password/group membership) are allowed")
        boolean writeEnabled() default true;

        /**
         * The users and groups allowed to perform mutating operations.
         *
         * @return the allowed users and groups, or an empty array for no restriction
         */
        @AttributeDefinition(name = "Write Principals",
                description = "restricts write access to these users/groups (member check), or empty for no restriction")
        String[] writePrincipals() default {};
    }

    /** the manager this plugin is registered with */
    @Reference
    private void bindManager(Manager service) {
        manager = service;
    }

    /** the current OSGi configuration */
    protected Config config;
    /** the JCR based operations of this plugin */
    protected JcrAuthorizableOperations jcrOperations;

    /**
     * Activates (or re-configures) the plugin and attaches it to the manager.
     *
     * @param bundleContext the bundle context
     * @param config        the OSGi configuration
     */
    @Activate
    @Modified
    protected void activate(final BundleContext bundleContext, final Config config) {
        this.config = config;
        this.jcrOperations = new JcrAuthorizableOperations();
        manager.plugins().attach(this);
    }

    /**
     * Detaches the plugin from the manager.
     */
    @Deactivate
    protected void deactivate() {
        manager.plugins().detach(this);
    }

    @Override
    public @NotNull String key() {
        return Optional.ofNullable(config).map(Config::key).orElse(KEY);
    }

    @Override
    public @NotNull String label() {
        return Optional.ofNullable(config).map(Config::label).orElse(LABEL);
    }

    @Override
    public int rank() {
        return Optional.ofNullable(config).map(Config::rank).orElse(RANK);
    }

    @Override
    public boolean isEnabled() {
        return config.enabled();
    }

    /**
     * Whether the current request's user may perform mutating operations - the same two-layer
     * check {@code Changes}/{@code PackageManager} use (see {@link AbstractToolsPlugin#isPrincipal}):
     * {@link Config#writeEnabled()} gates it globally, {@link Config#writePrincipals()} optionally
     * narrows it further to a configured set of users/groups.
     *
     * @param request the current request
     * @return 'true' if mutating operations are allowed for the request's user
     */
    protected boolean writeEnabled(@NotNull final SlingHttpServletRequest request) {
        return config.writeEnabled() && !AccessRules.isAnonymous(request)
                && isPrincipal(request, config.writePrincipals());
    }

    /**
     * The URI of the plugin's page.
     *
     * @return the page URI
     */
    public @NotNull String pageLink() {
        return manager.serverPath() + "." + key() + ".html";
    }

    /**
     * The URI of an action (a JSON request) of this plugin.
     *
     * @param action the action selector
     * @return the action URI
     */
    protected @NotNull String actionLink(@NotNull final String action) {
        return manager.serverPath() + "." + key() + "." + action + ".json";
    }

    /**
     * The Browser plugin's own page URI, without any path suffix - a plain string built from its
     * well-known selector key ('browser'), the same lightweight cross-plugin linking convention
     * every other plugin-to-plugin URL in this codebase already uses (no service lookup, just the
     * other plugin's known key) - used by the "Affected Paths" tab to link a path to where it can
     * actually be inspected.
     *
     * @return the Browser page URI
     */
    protected @NotNull String browserLink() {
        return manager.serverPath() + ".browser.html";
    }

    @Override
    public @NotNull List<Widget> widgets() {
        return List.of(new Page(key(), label(), rank(), this::pageLink));
    }

    @Override
    public @NotNull Result<?> process(@NotNull final SlingHttpServletRequest request,
                                      @NotNull final SlingHttpServletResponse response,
                                      @NotNull List<String> selectors) {
        switch (request.getMethod()) {
            case "GET":
                return processGet(request, response, selectors);
            case "POST":
                return processPost(request, response, selectors);
            default:
                return new Result<>(HttpServletResponse.SC_BAD_REQUEST);
        }
    }

    /**
     * The JCR session of the request.
     *
     * @param request the current request
     * @return the session, or 'null' if the request's resolver is not backed by a JCR session
     */
    protected @Nullable Session session(@NotNull final SlingHttpServletRequest request) {
        return request.getResourceResolver().adaptTo(Session.class);
    }

    /**
     * The target path of the request, i.e. its suffix.
     *
     * @param request the current request
     * @return the suffix path, or '/' if the request has none
     */
    protected @NotNull String targetPath(@NotNull final SlingHttpServletRequest request) {
        final RequestPathInfo pathInfo = request.getRequestPathInfo();
        return Optional.ofNullable(pathInfo.getSuffix()).filter(p -> !p.isEmpty()).orElse("/");
    }

    /**
     * Processes a GET request, dispatching by the next selector (the default is the plugin's page).
     *
     * @param request   the current request
     * @param response  the response
     * @param selectors the remaining selectors
     * @return the result of the request
     */
    public @NotNull Result<?> processGet(@NotNull final SlingHttpServletRequest request,
                                         @NotNull final SlingHttpServletResponse response,
                                         @NotNull List<String> selectors) {
        switch (Manager.consume(selectors, "")) {
            case "resource":
                return resource(request);
            case "tree":
                return treeNode(request);
            case "ancestors":
                return ancestorsOf(request);
            case "view":
                return viewAuthorizable(request);
            case "affectedPathsTab":
                return affectedPathsTab(request);
            case "authorizableIdSuggest":
                return authorizableIdSuggest(request);
            case "intermediatePathSuggest":
                return intermediatePathSuggest(request);
            case "query":
                return query(request);
            case "dialog":
                return dialog(request, Manager.consume(selectors, ""));
            default: {
                final Reader content = templateReader(getTemplate(new TemplateContext(new Values()
                        // pre-selects this path in the tree on initial load, see UsersTree
                        .with("users.path", targetPath(request))
                        // request-scoped (unlike everything else the "page" template needs, which
                        // is request-invariant and lives in the static 'templates' map below) -
                        // writeEnabled() now depends on the request's own user, see #writeEnabled
                        .with("users.writeEnabled", writeEnabled(request))
                ), "page"));
                return content != null ? new Result<>(content, HTML_TYPE) : new Result<>(SC_NOT_FOUND);
            }
        }
    }

    /**
     * The tree node (with its immediate children) addressed by the request's suffix path.
     *
     * @param request the current request
     * @return the tree node, or an error status result
     */
    protected @NotNull Result<?> treeNode(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            final AuthorizableTreeNode node = new JcrAuthorizableTree(session).nodeAt(targetPath(request));
            return node != null ? new Result<>(node) : new Result<>(SC_NOT_FOUND);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * The tree (folder) paths leading down to the authorizable addressed by the request's suffix
     * path - lets the client drill a jstree open down to a specific selection (initial page load,
     * browser back/forward navigation), see 'UsersTree#openNode'.
     *
     * @param request the current request
     * @return the list of ancestor folder paths, or an error status result
     */
    protected @NotNull Result<?> ancestorsOf(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            final List<String> ancestors = session != null
                    ? new JcrAuthorizableTree(session).ancestorsOf(targetPath(request)) : List.of();
            return new Result<>(ancestors);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /** the maximum number of search results and suggestions */
    protected static final int QUERY_LIMIT = 25;

    /**
     * Searches by the request's 'text' parameter (id/principal name wildcard pattern) and/or its
     * 'path' parameter (affected-path wildcard pattern), optionally restricted to the 'type'
     * parameter ('user'/'group') - backing the fixed search bar above the detail panel. The result
     * is always a Principal/Path/Rule table (same shape as the "Affected Paths" tab), but computed
     * differently per mode:
     * <ul>
     * <li>'text' given (with or without 'path'): each name-matching authorizable's own
     * <em>direct</em> affected paths, optionally further narrowed to just the ones matching 'path'
     * - a genuine AND of both criteria on the same principal, deliberately with no group-membership
     * inheritance (see {@link JcrAuthorizableOperations#directAffectedPaths}) - inheriting would
     * make this mode near-indistinguishable from the 'path'-only mode below, whose whole point is
     * to show every principal (very often a group) regardless of name.</li>
     * <li>'path' only: every ACL rule anywhere whose affected path matches the pattern, whichever
     * principal it names (see {@link JcrAuthorizableOperations#affectedPathsByPathPattern}).</li>
     * </ul>
     *
     * @param request the current request
     * @return the affected path entries found, or an error status result
     */
    protected @NotNull Result<?> query(@NotNull final SlingHttpServletRequest request) {
        final String text = StringUtils.trimToEmpty(request.getParameter("text"));
        final String path = StringUtils.trimToEmpty(request.getParameter("path"));
        if (text.isEmpty() && path.isEmpty()) {
            return new Result<>(List.of());
        }
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(List.of());
            }
            final String type = request.getParameter("type");
            final ResourceResolver resolver = request.getResourceResolver();
            final List<AffectedPathEntry> result = !text.isEmpty()
                    ? jcrOperations.directAffectedPaths(resolver, session, text, path, type, QUERY_LIMIT)
                    : jcrOperations.affectedPathsByPathPattern(resolver, session, path, type, QUERY_LIMIT);
            return new Result<>(result);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Autocomplete suggestions (plain id strings) for the Add to Group/Add Member dialogs'
     * "authorizableId" text field - deliberately reads the 'path' request parameter, not 'text',
     * the same generic convention the shared, unmodified {@code PathPicker} client widget
     * (sling/tools/script.js) already uses for path and node-type suggestions alike (see
     * {@code Changes#primaryTypeSuggest} for the precedent this follows) - lets that widget serve
     * this case too without knowing the difference. An optional 'type' parameter (see
     * {@link JcrAuthorizableOperations#find}) narrows the suggestions to just groups, for Add to
     * Group's own "authorizableId" field.
     *
     * @param request the current request
     * @return the list of matching ids, or an error status result
     */
    protected @NotNull Result<?> authorizableIdSuggest(@NotNull final SlingHttpServletRequest request) {
        final String text = StringUtils.trimToEmpty(request.getParameter("path"));
        if (text.isEmpty()) {
            return new Result<>(List.of());
        }
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(List.of());
            }
            final List<String> ids = new ArrayList<>();
            for (final AuthorizableRef ref : jcrOperations.find(session, text, request.getParameter("type"), QUERY_LIMIT)) {
                if (ref.getId() != null) {
                    ids.add(ref.getId());
                }
            }
            return new Result<>(ids);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Autocomplete suggestions for the "Intermediate Path" field of the Create User/System
     * User/Group dialogs. Jackrabbit resolves that field relative to the authorizable type's own
     * '/home/...' root (not as an absolute repository path) - picked via the request's 'type'
     * parameter ("group", defaulting to the plain/system user root, both of which live under the
     * same '/home/users' tree) - so this walks the JCR tree directly (like
     * {@link JcrAuthorizableTree#immediateChildren}) rather than reusing the shared
     * {@link #pathSuggestions}: that helper is gated by {@link Manager#isAllowedResource}, whose
     * default 'allowedPathPatterns' cover the generic Browser content tree ('/content', '/apps',
     * ...) but deliberately not '/home' at all, which would make every suggestion here silently
     * empty. Only actual 'rep:AuthorizableFolder' children are suggested - a leaf user/group node
     * isn't a valid place to nest another authorizable under.
     * <p>
     * A System User is <em>not</em> scoped to {@link JcrAuthorizableTree#SYSTEM_PATH} here even
     * though it is the one being created there: Jackrabbit's own {@code UserManager#createSystemUser}
     * requires the submitted 'intermediatePath' value to itself start with "system" (it is
     * <em>not</em> implicitly relative to that subtree the way a plain user's/group's path is
     * relative to their own root) - scoping the suggestion root to 'SYSTEM_PATH' would both hide
     * the "system" segment itself from ever being suggested (nothing to type it as an ordinary
     * completion of) and return values missing that required prefix if it did. Using the same
     * {@link JcrAuthorizableTree#USERS_PATH} root as a plain user naturally offers "system" as an
     * ordinary child while typing, and any further nesting under it once typed.
     *
     * @param request the current request
     * @return the list of suggested intermediate paths, or an error status result
     */
    protected @NotNull Result<?> intermediatePathSuggest(@NotNull final SlingHttpServletRequest request) {
        final String type = StringUtils.defaultString(request.getParameter("type"));
        final String root = "group".equals(type) ? JcrAuthorizableTree.GROUPS_PATH
                : JcrAuthorizableTree.USERS_PATH;
        final String partial = StringUtils.trimToEmpty(request.getParameter("path"));
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(List.of());
            }
            final String full = root + "/" + partial;
            final int lastSlash = full.lastIndexOf('/');
            final String parentPath = full.substring(0, lastSlash);
            final String prefix = full.substring(lastSlash + 1);
            final List<String> result = new ArrayList<>();
            if (session.nodeExists(parentPath)) {
                final NodeIterator iterator = session.getNode(parentPath).getNodes();
                while (iterator.hasNext() && result.size() < 20) {
                    final Node child = iterator.nextNode();
                    if (REP_AUTHORIZABLE_FOLDER.equals(child.getPrimaryNodeType().getName())
                            && StringUtils.startsWithIgnoreCase(child.getName(), prefix)) {
                        result.add(child.getPath().substring(root.length() + 1));
                    }
                }
            }
            result.sort(String.CASE_INSENSITIVE_ORDER);
            return new Result<>(result);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Processes a POST request (a mutating operation), dispatching by the next selector.
     *
     * @param request   the current request
     * @param response  the response
     * @param selectors the remaining selectors
     * @return the result of the request, forbidden if write operations are disabled
     */
    public @NotNull Result<?> processPost(@NotNull final SlingHttpServletRequest request,
                                          @NotNull final SlingHttpServletResponse response,
                                          @NotNull List<String> selectors) {
        if (!writeEnabled(request)) {
            return errorResult(SC_FORBIDDEN, "Write operations are disabled.");
        }
        switch (Manager.consume(selectors, "")) {
            case "createUser":
                return createUser(request);
            case "createSystemUser":
                return createSystemUser(request);
            case "createGroup":
                return createGroup(request);
            case "delete":
                return deleteAuthorizable(request);
            case "enable":
                return enableAuthorizable(request);
            case "disable":
                return disableAuthorizable(request);
            case "password":
                return changePassword(request);
            case "changeProfile":
                return changeProfile(request);
            case "addToGroup":
                return changeMembership(request, true);
            case "removeFromGroup":
                return changeMembership(request, false);
            default:
                return new Result<>(HttpServletResponse.SC_BAD_REQUEST);
        }
    }

    // Dialogs (loaded on demand, see the shared 'CPM.Dialog' client framework)

    /**
     * Renders the dialog with the given name.
     *
     * @param request the current request
     * @param name    the dialog name
     * @return the dialog content, or 'not found' for an unknown dialog
     */
    protected @NotNull Result<?> dialog(@NotNull final SlingHttpServletRequest request, @NotNull final String name) {
        switch (name) {
            case "createUser":
                return renderDialog(DIALOGS_ROOT + "createUser.html", new Values()
                        .with("dialog.action", actionLink("createUser"))
                        .with("dialog.intermediatePathSuggest", actionLink("intermediatePathSuggest") + "?type=user"));
            case "createSystemUser":
                return renderDialog(DIALOGS_ROOT + "createSystemUser.html", new Values()
                        .with("dialog.action", actionLink("createSystemUser"))
                        .with("dialog.intermediatePathSuggest", actionLink("intermediatePathSuggest") + "?type=systemUser"));
            case "createGroup":
                return renderDialog(DIALOGS_ROOT + "createGroup.html", new Values()
                        .with("dialog.action", actionLink("createGroup"))
                        .with("dialog.intermediatePathSuggest", actionLink("intermediatePathSuggest") + "?type=group"));
            case "enable":
                return authorizableDialog(request, "/sling/tools/dialogs/confirm.html", info -> new Values()
                        .with("dialog.action", actionLink("enable") + info.getPath())
                        .with("dialog.title", "Enable " + typeLabel(info.getType()))
                        .with("dialog.message", "Enable " + typeLabel(info.getType()) + " '" + info.getId() + "'?"));
            case "delete":
                return deleteDialog(request);
            case "disable":
                return authorizableDialog(request, DIALOGS_ROOT + "disable.html", info -> new Values()
                        .with("dialog.action", actionLink("disable") + info.getPath()));
            case "password":
                return authorizableDialog(request, DIALOGS_ROOT + "password.html", info -> new Values()
                        .with("dialog.action", actionLink("password") + info.getPath()));
            case "changeProfile":
                return changeProfileDialog(request);
            case "addToGroup":
                return authorizableDialog(request, DIALOGS_ROOT + "addToGroup.html", info -> new Values()
                        .with("dialog.action", actionLink("addToGroup") + info.getPath())
                        .with("dialog.authorizableIdSuggest", actionLink("authorizableIdSuggest")));
            case "addMember":
                return authorizableDialog(request, DIALOGS_ROOT + "addMember.html", info -> new Values()
                        .with("dialog.action", actionLink("addToGroup") + info.getPath())
                        .with("dialog.authorizableIdSuggest", actionLink("authorizableIdSuggest")));
            case "removeFromGroup": {
                // both sides of the relationship are known here: the path-resolved authorizable
                // (the current selection) and 'authorizableId' (the row the Remove button was
                // clicked on) - 'role' says which one is the member and which is the group, same
                // meaning as in #changeMembership
                final String authorizableId = StringUtils.defaultString(request.getParameter("authorizableId"));
                final boolean memberRole = "member".equals(request.getParameter("role"));
                return authorizableDialog(request, "/sling/tools/dialogs/confirm.html", info -> {
                    final String memberLabel = memberRole ? info.getId() : authorizableId;
                    final String groupLabel = memberRole ? authorizableId : info.getId();
                    return new Values()
                            .with("dialog.action", actionLink("removeFromGroup") + info.getPath()
                                    + "?authorizableId=" + urlEncode(authorizableId)
                                    + "&role=" + (memberRole ? "member" : "group"))
                            .with("dialog.title", "Remove Membership")
                            .with("dialog.message", "Remove '" + memberLabel + "' from group '" + groupLabel + "'?");
                });
            }
            default:
                return new Result<>(SC_NOT_FOUND);
        }
    }

    /**
     * The "Affected Paths" tab's content - a Path/Type/Privileges table of every ACL rule that
     * grants or denies a privilege to the addressed authorizable's principal, the User Manager
     * equivalent of Package Manager's Coverage dialog. Lazily loaded (see 'LazyTabPane' in
     * {@code tools/script.js}) on first activating that tab, not eagerly with the rest of the
     * detail view, since it is a full ACL scan ({@link JcrAuthorizableOperations#affectedPaths})
     * not always looked at. Always available, not gated by {@link Config#writeEnabled()}.
     *
     * @param request the current request
     * @return the tab content, or an error status result
     */
    protected @NotNull Result<?> affectedPathsTab(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (authorizable == null) {
                return new Result<>(SC_NOT_FOUND);
            }
            final List<AffectedPathEntry> entries = jcrOperations.affectedPaths(request.getResourceResolver(), authorizable);
            final Reader content = templateReader(getTemplate(new TemplateContext(new Values()
                    .with("affectedPaths.entries", entries)
                    .with("affectedPaths.browserUri", browserLink())
            ), "/sling/usermgr/details/affectedPathsTab.html"));
            return content != null ? new Result<>(content, HTML_TYPE) : new Result<>(SC_NOT_FOUND);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Opens the "Change Profile" dialog for a regular user, pre-filled with the user's current
     * 'profile' properties (see {@link JcrAuthorizableOperations#profileProperties}) - a generic
     * name/value editor, not a fixed set of form fields, since 'profile' properties have no fixed
     * schema (matching the legacy Composum Nodes tool this was ported from). Not reusing
     * {@link #authorizableDialog} since it only exposes {@link AuthorizableInfo}, not the session
     * this also needs.
     *
     * @param request the current request
     * @return the dialog content, or an error status result
     */
    protected @NotNull Result<?> changeProfileDialog(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (!(authorizable instanceof User)) {
                return new Result<>(SC_NOT_FOUND);
            }
            return renderDialog(DIALOGS_ROOT + "changeProfile.html", new Values()
                    .with("dialog.action", actionLink("changeProfile") + authorizable.getPath())
                    .with("profile.entries", jcrOperations.profileProperties(session, authorizable.getPath())));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Applies the "Change Profile" dialog's submission - 'name'/'value' are parallel, repeated
     * request parameters (one pair per row, same convention the Changes plugin's own multi-value
     * property editor uses), replacing the user's entire 'profile' property set (see
     * {@link JcrAuthorizableOperations#updateProfile}). A row with a blank name is silently
     * dropped (an unfilled extra "Add" row), matching the same "stray empty row" handling this
     * project's other row-based editors already use.
     *
     * @param request the current request
     * @return the result holding the path of the changed user, or an error result
     */
    protected @NotNull Result<?> changeProfile(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (!(authorizable instanceof User)) {
                return new Result<>(SC_NOT_FOUND);
            }
            final String[] names = request.getParameterValues("name");
            final String[] values = request.getParameterValues("value");
            final Map<String, String> properties = new LinkedHashMap<>();
            if (names != null) {
                for (int i = 0; i < names.length; i++) {
                    final String name = StringUtils.trimToEmpty(names[i]);
                    if (!name.isEmpty()) {
                        properties.put(name, values != null && i < values.length
                                ? StringUtils.defaultString(values[i]) : "");
                    }
                }
            }
            jcrOperations.updateProfile(session, authorizable.getPath(), properties);
            return new Result<>(Map.of("path", targetPath(request)));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Encodes a value for use as URL parameter.
     *
     * @param value the value to encode
     * @return the UTF-8 URL encoded value
     */
    protected @NotNull String urlEncode(@NotNull final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Renders the given dialog template against the authorizable addressed by the request.
     *
     * @param request      the current request
     * @param templatePath the path of the dialog template
     * @param values       provides the template values for the addressed authorizable
     * @return the dialog content, or an error status result
     */
    protected @NotNull Result<?> authorizableDialog(@NotNull final SlingHttpServletRequest request,
                                                     @NotNull final String templatePath,
                                                     @NotNull final Function<AuthorizableInfo, Values> values) {
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (authorizable == null) {
                return new Result<>(SC_NOT_FOUND);
            }
            return renderDialog(templatePath, values.apply(jcrOperations.info(authorizable)));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * The "Delete" confirm dialog for the tree toolbar's own selection - unlike every other
     * dialog case, the selected path may be either a leaf {@link Authorizable} (the common case,
     * handled exactly as before via {@link #authorizableDialog}) or a plain intermediate
     * 'rep:AuthorizableFolder' tree node, which isn't an {@link Authorizable} at all and needs its
     * own warning message, since deleting one recursively removes everything nested under it
     * (users, groups, subfolders alike) - see {@link #deleteAuthorizable}/
     * {@link JcrAuthorizableOperations#deleteFolder} for the actual removal.
     *
     * @param request the current request
     * @return the dialog content, or an error status result
     */
    protected @NotNull Result<?> deleteDialog(@NotNull final SlingHttpServletRequest request) {
        final String path = targetPath(request);
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            if (jcrOperations.isFolder(session, path)) {
                final String name = StringUtils.defaultIfBlank(StringUtils.substringAfterLast(path, "/"), path);
                return renderDialog("/sling/tools/dialogs/confirm.html", new Values()
                        .with("dialog.action", actionLink("delete") + path)
                        .with("dialog.title", "Delete Folder")
                        .with("dialog.message", "Delete folder '" + name
                                + "' and everything under it? This cannot be undone."));
            }
            final Authorizable authorizable = jcrOperations.open(session, path);
            if (authorizable == null) {
                return new Result<>(SC_NOT_FOUND);
            }
            final AuthorizableInfo info = jcrOperations.info(authorizable);
            return renderDialog("/sling/tools/dialogs/confirm.html", new Values()
                    .with("dialog.action", actionLink("delete") + info.getPath())
                    .with("dialog.title", "Delete " + typeLabel(info.getType()))
                    .with("dialog.message", "Delete " + typeLabel(info.getType()) + " '" + info.getId() + "'?"));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * The display label of an authorizable type.
     *
     * @param type the type ('user', 'system-user' or 'group')
     * @return the label of the type
     */
    protected @NotNull String typeLabel(@NotNull final String type) {
        switch (type) {
            case "system-user":
                return "System User";
            case "group":
                return "Group";
            default:
                return "User";
        }
    }

    /**
     * Renders a dialog template.
     *
     * @param templatePath the path of the dialog template
     * @param values       the template values
     * @return the dialog content, or 'not found' if the template is not available
     */
    protected @NotNull Result<?> renderDialog(@NotNull final String templatePath, @NotNull final Values values) {
        final Reader content = templateReader(getTemplate(new TemplateContext(new Values().with(values)), templatePath));
        return content != null ? new Result<>(content, HTML_TYPE) : new Result<>(SC_NOT_FOUND);
    }

    // Write operations

    /**
     * Builds an error result with a message.
     *
     * @param statusCode the HTTP status code
     * @param message    the error message (a default message if 'null')
     * @return the error result
     */
    protected @NotNull Result<?> errorResult(final int statusCode, @Nullable final String message) {
        return new Result<>(statusCode, Map.of("message", StringUtils.defaultString(message, "Request failed.")));
    }

    /**
     * Maps a write operation's {@link RepositoryException} to the most fitting HTTP status - most
     * of the concrete exceptions the JCR/Jackrabbit user API actually throws here are entirely
     * expectable consequences of bad input (a duplicate id, an intermediate path the repository
     * itself rejects - e.g. a System User's must live under the 'system' subtree, see
     * {@link #intermediatePathSuggest} - or a write blocked by the repository's own ACLs), not
     * genuine server failures, so they should surface as a 4xx client error rather than the
     * generic 500 a plain, uncategorized 'RepositoryException' would otherwise map to. Falls back
     * to 500 for anything not specifically recognized, exactly as before this method existed.
     *
     * @param ex the exception thrown by the operation
     * @return the HTTP status code
     */
    protected int statusFor(@NotNull final RepositoryException ex) {
        if (ex instanceof AuthorizableExistsException) {
            return SC_CONFLICT;
        }
        if (ex instanceof ConstraintViolationException) {
            return SC_BAD_REQUEST;
        }
        if (ex instanceof AccessDeniedException) {
            return SC_FORBIDDEN;
        }
        return SC_INTERNAL_SERVER_ERROR;
    }

    /**
     * Creates a user from the request parameters (id, password, intermediatePath).
     *
     * @param request the current request
     * @return the result holding the path of the new user, or an error result
     */
    protected @NotNull Result<?> createUser(@NotNull final SlingHttpServletRequest request) {
        final String id = request.getParameter("id");
        final String password = request.getParameter("password");
        if (StringUtils.isBlank(id) || StringUtils.isBlank(password)) {
            return errorResult(SC_BAD_REQUEST, "Id and password are required.");
        }
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            final Authorizable authorizable = jcrOperations.createUser(session, id, password,
                    request.getParameter("intermediatePath"));
            return new Result<>(Map.of("path", StringUtils.defaultString(authorizable.getPath())));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Creates a system user from the request parameters (id, intermediatePath).
     *
     * @param request the current request
     * @return the result holding the path of the new system user, or an error result
     */
    protected @NotNull Result<?> createSystemUser(@NotNull final SlingHttpServletRequest request) {
        final String id = request.getParameter("id");
        if (StringUtils.isBlank(id)) {
            return errorResult(SC_BAD_REQUEST, "Id is required.");
        }
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            final Authorizable authorizable = jcrOperations.createSystemUser(session, id,
                    request.getParameter("intermediatePath"));
            return new Result<>(Map.of("path", StringUtils.defaultString(authorizable.getPath())));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Creates a group from the request parameters (id, intermediatePath).
     *
     * @param request the current request
     * @return the result holding the path of the new group, or an error result
     */
    protected @NotNull Result<?> createGroup(@NotNull final SlingHttpServletRequest request) {
        final String id = request.getParameter("id");
        if (StringUtils.isBlank(id)) {
            return errorResult(SC_BAD_REQUEST, "Id is required.");
        }
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            final Authorizable authorizable = jcrOperations.createGroup(session, id,
                    request.getParameter("intermediatePath"));
            return new Result<>(Map.of("path", StringUtils.defaultString(authorizable.getPath())));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Deletes the authorizable or intermediate folder addressed by the request.
     *
     * @param request the current request
     * @return the result holding the deleted path and its parent path, or an error result
     */
    protected @NotNull Result<?> deleteAuthorizable(@NotNull final SlingHttpServletRequest request) {
        final String path = targetPath(request);
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            // unlike a package's synthetic tree path, an authorizable's (or folder's own) path is
            // a real, persistent JCR node - the parent 'rep:AuthorizableFolder' it sits in is
            // never pruned just because it becomes empty, so (unlike
            // PackageManager#deletePackage) the parent is always still there after the delete, no
            // "surviving ancestor" search needed
            final String parent = StringUtils.defaultIfBlank(StringUtils.substringBeforeLast(path, "/"), "/");
            if (jcrOperations.isFolder(session, path)) {
                // a plain intermediate tree folder, not an Authorizable at all - see #deleteDialog
                jcrOperations.deleteFolder(session, path);
                return new Result<>(Map.of("deleted", path, "parent", parent));
            }
            final Authorizable authorizable = jcrOperations.open(session, path);
            if (authorizable == null) {
                return new Result<>(SC_NOT_FOUND);
            }
            jcrOperations.delete(session, authorizable);
            return new Result<>(Map.of("deleted", path, "parent", parent));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Enables the user addressed by the request.
     *
     * @param request the current request
     * @return the result holding the path of the user, or an error result
     */
    protected @NotNull Result<?> enableAuthorizable(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (!(authorizable instanceof User)) {
                return new Result<>(SC_NOT_FOUND);
            }
            jcrOperations.enable(session, (User) authorizable);
            return new Result<>(Map.of("path", targetPath(request)));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Disables the user addressed by the request (with the optional parameter reason).
     *
     * @param request the current request
     * @return the result holding the path of the user, or an error result
     */
    protected @NotNull Result<?> disableAuthorizable(@NotNull final SlingHttpServletRequest request) {
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (!(authorizable instanceof User)) {
                return new Result<>(SC_NOT_FOUND);
            }
            jcrOperations.disable(session, (User) authorizable, request.getParameter("reason"));
            return new Result<>(Map.of("path", targetPath(request)));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Sets a new password (request parameter password) for the user addressed by the request.
     *
     * @param request the current request
     * @return the result holding the path of the user, or an error result
     */
    protected @NotNull Result<?> changePassword(@NotNull final SlingHttpServletRequest request) {
        final String password = request.getParameter("password");
        if (StringUtils.isBlank(password)) {
            return errorResult(SC_BAD_REQUEST, "Password is required.");
        }
        try {
            final Session session = session(request);
            final Authorizable authorizable = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (!(authorizable instanceof User)) {
                return new Result<>(SC_NOT_FOUND);
            }
            jcrOperations.changePassword(session, (User) authorizable, password);
            return new Result<>(Map.of("path", targetPath(request)));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    /**
     * Adds or removes a group membership - the single, symmetric operation backing both entry
     * points (a user/system-user/group's own "Groups" tab, and a group's own "Members" tab): the
     * request's suffix path is always the <em>currently selected</em> authorizable, and 'role'
     * says which side of the relationship that is - 'member' (the "Add to Group"/Groups-tab
     * case: the selection is the member, 'authorizableId' names the target group) or 'group'
     * (the "Add Member"/Members-tab case: the selection is the group, 'authorizableId' names the
     * target member). No divergent handling per entry point beyond resolving that one flag.
     *
     * @param request the current request
     * @param add     'true' to add the membership, 'false' to remove it
     * @return the result holding the path of the selected authorizable, or an error result
     */
    protected @NotNull Result<?> changeMembership(@NotNull final SlingHttpServletRequest request, final boolean add) {
        final String authorizableId = request.getParameter("authorizableId");
        final boolean memberRole = "member".equals(request.getParameter("role"));
        if (StringUtils.isBlank(authorizableId)) {
            return errorResult(SC_BAD_REQUEST, "authorizableId is required.");
        }
        try {
            final Session session = session(request);
            final Authorizable selected = session != null ? jcrOperations.open(session, targetPath(request)) : null;
            if (selected == null) {
                return new Result<>(SC_NOT_FOUND);
            }
            final Group group;
            final Authorizable member;
            if (memberRole) {
                member = selected;
                final Authorizable target = jcrOperations.findById(session, authorizableId);
                if (!(target instanceof Group)) {
                    return errorResult(SC_BAD_REQUEST, "'" + authorizableId + "' is not a group.");
                }
                group = (Group) target;
            } else {
                if (!(selected instanceof Group)) {
                    return errorResult(SC_BAD_REQUEST, "'" + targetPath(request) + "' is not a group.");
                }
                group = (Group) selected;
                member = jcrOperations.findById(session, authorizableId);
                if (member == null) {
                    return errorResult(SC_BAD_REQUEST, "'" + authorizableId + "' does not exist.");
                }
            }
            if (add) {
                jcrOperations.addToGroup(session, group, member);
            } else {
                jcrOperations.removeFromGroup(session, group, member);
            }
            return new Result<>(Map.of("path", targetPath(request)));
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return errorResult(statusFor(ex), ex.getMessage());
        }
    }

    // Read operations

    /**
     * The detail view for the request's suffix path: for an authorizable (leaf), a property
     * table + action bar (branching between {@code details/user.html} - used for both regular
     * and system users, with {@code info.systemUser} distinguishing them - and
     * {@code details/group.html}); for an intermediate ('rep:AuthorizableFolder') node, a
     * navigable, non-recursive list of its immediate children instead (see
     * {@link JcrAuthorizableTree#immediateChildren} - unlike
     * {@link com.composum.sling.packages.PackageManager#viewPackage}'s recursive
     * {@code leavesUnder}, walking a whole id-hash bucket subtree does not scale).
     *
     * @param request the current request
     * @return the detail view content, or an error status result
     */
    protected @NotNull Result<?> viewAuthorizable(@NotNull final SlingHttpServletRequest request) {
        final String path = targetPath(request);
        if ("/".equals(path)) {
            return new Result<>(SC_NOT_FOUND);
        }
        try {
            final Session session = session(request);
            if (session == null) {
                return new Result<>(SC_INTERNAL_SERVER_ERROR);
            }
            // an authorizable path is resolved directly against the UserManager, independent of
            // the tree structure - only if that fails is the path treated as an intermediate
            // ('rep:AuthorizableFolder') node instead, same ordering as PackageManager#viewPackage
            final Authorizable authorizable = jcrOperations.open(session, path);
            if (authorizable != null) {
                final AuthorizableInfo info = jcrOperations.info(authorizable);
                if ("user".equals(info.getType())) {
                    // regular users only - see AuthorizableInfo#profile's own Javadoc
                    info.setProfile(jcrOperations.profileProperties(session, authorizable.getPath()));
                }
                final String template = "group".equals(info.getType())
                        ? "/sling/usermgr/details/group.html" : "/sling/usermgr/details/user.html";
                final Reader content = templateReader(getTemplate(new TemplateContext(new Values()
                        .with("users.actions", (Supplier<?>) () -> actions(request, info))
                        .with("users.info", (Supplier<?>) () -> valuesOf(info))
                        .with("users.writeEnabled", writeEnabled(request))
                        .with("users.affectedPathsTabUri", actionLink("affectedPathsTab") + info.getPath())
                ), template));
                return content != null ? new Result<>(content, HTML_TYPE) : new Result<>(SC_NOT_FOUND);
            }
            // a genuine 'rep:AuthorizableFolder' node with zero children (e.g. a Jackrabbit
            // id-hash bucket emptied out by deleting the authorizables that used to live in it)
            // is a real, navigable node - it renders as an empty folder view, not a 404; only a
            // path that isn't a node at all gets the 404
            if (!session.nodeExists(path)) {
                return new Result<>(SC_NOT_FOUND);
            }
            final List<AuthorizableRef> children = new JcrAuthorizableTree(session).immediateChildren(path);
            return viewFolder(children);
        } catch (RepositoryException ex) {
            LOG.error(ex.getMessage(), ex);
            return new Result<>(SC_INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * The detail view of an intermediate folder.
     *
     * @param entries the immediate children of the folder
     * @return the folder view content
     */
    protected @NotNull Result<?> viewFolder(@NotNull final List<AuthorizableRef> entries) {
        final Reader content = templateReader(getTemplate(new TemplateContext(new Values()
                .with("users.actions", List.<Values>of())
                .with("users.entries", entries)
        ), "/sling/usermgr/details/folder.html"));
        return content != null ? new Result<>(content, HTML_TYPE) : new Result<>(SC_NOT_FOUND);
    }

    // The Principal tab's own action group (rendered server-side, see details/toolbar.html +
    // details/action*.html, reused verbatim from the Package Manager's own generic pattern) -
    // Enable/Disable/Change Password/Change Profile. "Delete" moved out of this tab-scoped
    // toolbar into the tree-bar's "Changes" dropdown (usermgr/toolbar.html, UsersChangeMenu in
    // script.js), which is always present regardless of what is currently selected - matching the
    // Browser's own node-toolbar dropdown, whose Delete/Move/Copy/Paste actions are likewise not
    // tied to the currently displayed detail content, just to the tree's current selection.
    // "Add to Group"/"Add Member" are separate, always-present action groups of their own
    // (details/addToGroupAction.html/addMemberAction.html) that TabActionSwitcher (script.js)
    // shows only while the matching tab (Groups/Members) is active; a Groups/Members row's own
    // "Remove" button lives inline on the row itself (details/groupsEntry.html/membersEntry.html),
    // not in any action group at all.

    /**
     * Builds the values of a single action button.
     *
     * @param key   the action key
     * @param icon  the icon name
     * @param label the button label
     * @return the action values
     */
    protected @NotNull Values action(@NotNull final String key, @NotNull final String icon, @NotNull final String label) {
        return new Values().with("key", key).with("icon", icon).with("label", label);
    }

    /**
     * Builds the values of a group of actions.
     *
     * @param groupedActions the actions of the group
     * @return the action group values
     */
    protected @NotNull Values actionGroup(@NotNull final Values... groupedActions) {
        return new Values().with("group", true).with("actions", List.of(groupedActions));
    }

    /**
     * Builds the actions available for the given authorizable.
     *
     * @param request the current request
     * @param info    the info of the authorizable
     * @return the action groups, empty if write operations are not allowed or not applicable
     */
    protected @NotNull List<Values> actions(@NotNull final SlingHttpServletRequest request,
                                            @NotNull final AuthorizableInfo info) {
        final List<Values> result = new ArrayList<>();
        final boolean writeEnabled = writeEnabled(request);
        if (writeEnabled) {
            // enable/disable/password only make sense for a regular user - a system user has no
            // interactive login, and a group has neither state
            if ("user".equals(info.getType())) {
                result.add(actionGroup(
                        info.isDisabled() ? action("enable", "check-lg", "Enable")
                                : action("disable", "x-lg", "Disable"),
                        action("password", "key", "Change Password"),
                        action("changeProfile", "person-vcard", "Change Profile")));
            }
        }
        return result;
    }

    /** the template factories of this plugin by template key */
    public final Map<String, TemplateBuilder.Factory> templates = Map.of(
            "page", current -> new Template("/sling/usermgr/page.html",
                    new TemplateContext(current, new Values()
                            .with("page", new Values()
                                    .with("key", key())
                                    .with("link", pageLink())
                                    .with("label", label())
                                    .with("title", "Composum User Manager"))
                            .with("users", new Values()
                                    .with("uri", pageLink())
                                    .with("tree", manager.serverPath() + "." + key() + ".tree.json")
                                    .with("ancestors", manager.serverPath() + "." + key() + ".ancestors.json")
                                    .with("view", manager.serverPath() + "." + key() + ".view.json")
                                    .with("query", manager.serverPath() + "." + key() + ".query.json")
                                    .with("dialog", manager.serverPath() + "." + key() + ".dialog.")
                                    .with("browser", browserLink()))
                            .with("html.cssClasses", (Supplier<?>) () -> getHtmlCssClasses("usermgr-page"))
                            .with(toolsValues())
                    ), this)
    );

    @Override
    public @Nullable Template getTemplate(@NotNull TemplateContext context, @NotNull String key) {
        return Optional.ofNullable(templates.get(key))
                .map(factory -> factory.create(context))
                .orElse(key.startsWith("/") ? new Template(key, context, this) : null);
    }
}
