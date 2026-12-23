package com.composum.aem.browser;

import com.composum.sling.browser.Actions;
import com.composum.sling.browser.Browser;
import com.composum.sling.browser.DefaultActions;
import com.composum.sling.tools.Common;
import com.composum.sling.tools.PlatformConfig;
import com.composum.sling.tools.Result;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import lombok.Getter;
import org.apache.commons.io.IOUtils;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.SlingHttpServletResponse;
import org.apache.sling.api.resource.Resource;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

import javax.jcr.Session;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.composum.aem.AemCommon.CQ_DIALOG;
import static com.composum.aem.AemCommon.CQ_PAGE;
import static com.composum.aem.AemCommon.DAM_ASSET;
import static com.composum.aem.AemCommon.EXT_HTML;
import static com.composum.aem.AemCommon.JCR_CONTENT;
import static com.composum.aem.AemCommon.JCR_PRIMARY_TYPE;
import static com.composum.aem.AemCommon.NT_FOLDER;
import static com.composum.aem.AemCommon.ORDERED_FOLDER;
import static com.composum.aem.AemCommon.SLING_FOLDER;
import static com.composum.aem.AemCommon.SLING_RESOURCE_TYPE;

/**
 * AEM-specific extension of {@link DefaultActions}: adds "edit"/"manage"/"activate"/"deactivate"
 * actions for author instances, on top of the generic actions inherited from {@link DefaultActions}.
 * Registered with a higher default {@link Config#rank() rank} than {@link DefaultActions} so that
 * {@code Browser} prefers this implementation whenever both are present.
 */
@Component(service = {Actions.class, AemActions.class}, immediate = true)
@Designate(ocd = AemActions.Config.class)
public class AemActions extends DefaultActions {

    /** this action set's default selection rank */
    public static final int RANK = 5000;

    /**
     * Default constructor.
     */
    public AemActions() {
    }

    /**
     * OSGi metatype configuration for this action set's selection rank.
     */
    @ObjectClassDefinition(name = "Composum Browser AEM Actions")
    public @interface Config {

        /**
         * This action set's selection rank.
         *
         * @return this action set's selection rank
         */
        @AttributeDefinition()
        int rank() default AemActions.RANK;

        /**
         * The path patterns to skip during a deep tree activation.
         *
         * @return path patterns to skip (with their whole subtree) during a deep tree activation
         */
        @AttributeDefinition(name = "Deep Activation Exclude Patterns")
        String[] deepActivationExcludePatterns() default {};
    }

    /** the classpath resource of the page showing a component dialog */
    private static final String DIALOG_PAGE = "/com/composum/aem/browser/component-dialog.html";

    private static final String DIALOG_PAGE_TYPE = "text/html;charset=utf-8";

    /** child resources whose name matches this are skipped during a deep tree activation - JCR system/ACL nodes are not independently replicable resources, and are handled implicitly by their parent's replication */
    public static final Pattern JCR_SYSTEM_NODE = Pattern.compile("^(jcr|rep):.*$");

    /** resource types treated as a folder/page for the purpose of a deep tree activation and manage action */
    public static final List<String> FOLDER_TYPES = List.of(
            NT_FOLDER, SLING_FOLDER, ORDERED_FOLDER, CQ_PAGE
    );

    /** the configured deep-activation exclude patterns (see {@link Config#deepActivationExcludePatterns()}) */
    protected List<Pattern> deepActivationExcludePatterns;

    @Reference
    private PlatformConfig platformConfig;

    /** the browser plugin this action set is registered with */
    @Reference
    protected Browser browser;

    @Override
    protected Browser browser() {
        return browser;
    }

    /** the bundle context this action set was activated with */
    protected BundleContext bundleContext;
    /** the current OSGi configuration */
    protected Config config;

    /**
     * Applies the given configuration.
     *
     * @param bundleContext the bundle context of this component
     * @param config        the current OSGi configuration
     */
    @Activate
    @Modified
    protected void activate(final BundleContext bundleContext, final Config config) {
        this.bundleContext = bundleContext;
        this.config = config;
        this.deepActivationExcludePatterns = Common.patternList(config.deepActivationExcludePatterns());
    }

    /**
     * The closest {@code cq:Page} ancestor of the given resource.
     *
     * @param resource the resource to start searching from
     * @param types    the primary node types of the ancestors to look for
     * @return the closest {@code cq:Page} ancestor of the given resource (or the resource itself),
     * or {@code null} if none is found
     */
    protected @Nullable Resource containingParent(@Nullable Resource resource, List<String> types) {
        while (resource != null && !types.contains(resource.getValueMap().get(JCR_PRIMARY_TYPE, String.class))) {
            resource = resource.getParent();
        }
        return resource;
    }

    @Override
    protected @Nullable String displayUrl(@Nullable final Resource target) {
        String url = super.displayUrl(target);
        return url != null ? (platformConfig.runmodes().contains("author") ? url + "?wcmmode=disabled" : url) : null;
    }

    /**
     * Whether the given resource is eligible for activation/deactivation.
     *
     * @param target the resource to check
     * @return whether the given resource is eligible for activation/deactivation
     */
    protected boolean isPublishTarget(@Nullable final Resource target) {
        if (target != null) {
            final String path = target.getPath();
            return !path.matches("^/content/dam$") && path.matches("^/(content|conf|etc)/.*");
        }
        return false;
    }

    /**
     * Whether the given DAM asset is a Content Fragment rather than a plain binary asset (image,
     * PDF, ...): Content Fragments carry AEM's {@code contentFragment} flag on their {@code
     * jcr:content} node.
     *
     * @param asset a {@code dam:Asset} resource
     * @return whether the asset is a Content Fragment
     */
    protected boolean isContentFragment(@NotNull final Resource asset) {
        final Resource content = asset.getChild(JCR_CONTENT);
        return content != null && content.getValueMap().get("contentFragment", false);
    }

    /**
     * The AEM page/asset editor URL for the resource's containing page, Content Fragment, or (for
     * a plain binary asset, which has no such editor) its asset details view.
     *
     * @param target the resource to build an editor link for
     * @return the AEM editor URL for the resource, or {@code null} if the resource is not editable
     */
    protected @Nullable String editorUrl(@Nullable Resource target) {
        if (target != null) {
            if (!isPublishTarget(target)) {
                return null;
            }
            final String path = target.getPath();
            if (path.matches("^/content/dam(/.*)?")) {
                final Resource asset = containingParent(target, Collections.singletonList(DAM_ASSET));
                if (asset == null) {
                    return null;
                }
                // a Content Fragment is edited through the same editor shell as pages/Experience
                // Fragments; a plain binary asset has no such editor, only its details/metadata view
                return isContentFragment(asset)
                        ? targetUrl(asset, "/editor.html", EXT_HTML)
                        : targetUrl(asset, "/assetdetails.html");
            } else if (path.matches("^/content/.*")
                    && (target = containingParent(target, Collections.singletonList(CQ_PAGE))) != null) {
                return targetUrl(target, "/editor.html", EXT_HTML);
            }
        }
        return null;
    }

    /**
     * The page properties dialog of the Sites console for the resource's containing page.
     *
     * @param target the resource to build a properties link for
     * @return the URL of the page properties, or {@code null} if the resource is not part of a page
     */
    protected @Nullable String propertiesUrl(@Nullable final Resource target) {
        if (target != null && target.getPath().matches("^/content/(?!dam(/|$)).*")) {
            final Resource page = containingParent(target, Collections.singletonList(CQ_PAGE));
            if (page != null) {
                return "/mnt/overlay/wcm/core/content/sites/properties.html?item="
                        + URLEncoder.encode(page.getPath(), StandardCharsets.UTF_8)
                        .replace("+", "%20").replace("%2F", "/");
            }
        }
        return null;
    }

    /**
     * The edit dialog of the component instance the resource belongs to, opened standalone. The
     * component is the resource or its nearest ancestor with a resource type, inside the page
     * content; the dialog is addressed through {@code /mnt/override}, where the resource merger
     * provides the dialog inherited from the resource super types.
     *
     * @param target the resource to build a dialog link for
     * @return the URL of the dialog, or {@code null} if the resource belongs to no component with a
     * dialog
     */
    protected @Nullable String dialogUrl(@Nullable final Resource target) {
        if (target == null || !target.getPath().matches("^/(content(?!/dam/)|conf)/.*/jcr:content/.*")) {
            return null;
        }
        Resource component = target;
        String resourceType = null;
        while (component != null && !JCR_CONTENT.equals(component.getName())) {
            resourceType = component.getValueMap().get(SLING_RESOURCE_TYPE, String.class);
            if (resourceType != null) {
                break;
            }
            component = component.getParent();
        }
        if (resourceType == null) {
            return null;
        }
        final Resource definition = component.getResourceResolver().getResource(resourceType);
        return definition != null && hasDialog(definition)
                ? "/mnt/override" + definition.getPath() + "/_cq_dialog.html" + component.getPath()
                : null;
    }

    /**
     * The page which shows the edit dialog of a component on its own: the dialog alone is rendered
     * closed by AEM, this page loads it into a frame and opens it.
     *
     * @param target the selected resource
     * @return the HTML page, or 'not found' if the resource has no component dialog
     */
    protected @NotNull Result<?> componentDialog(@Nullable final Resource target) {
        final String dialogUrl = dialogUrl(target);
        if (dialogUrl != null) {
            try (final InputStream template = AemActions.class.getResourceAsStream(DIALOG_PAGE)) {
                if (template != null) {
                    final String page = IOUtils.toString(template, StandardCharsets.UTF_8)
                            .replace("${dialog}", browser().manager.xssapi().encodeForHTMLAttr(dialogUrl));
                    return new Result<>(new StringReader(page), DIALOG_PAGE_TYPE);
                }
            } catch (IOException ex) {
                return new Result<>(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            }
        }
        return new Result<>(HttpServletResponse.SC_NOT_FOUND);
    }

    /**
     * Searches a component definition and its super types for an edit dialog.
     *
     * @param definition the component resource (below '/apps' or '/libs')
     * @return whether an edit dialog is defined
     */
    protected boolean hasDialog(@NotNull Resource definition) {
        for (int depth = 0; definition != null && depth < 10; depth++) {
            if (definition.getChild(CQ_DIALOG) != null) {
                return true;
            }
            final String superType = definition.getResourceSuperType();
            definition = superType != null ? definition.getResourceResolver().getResource(superType) : null;
        }
        return false;
    }

    /**
     * The AEM Assets/Sites/Experience-Fragments management console URL for the resource.
     *
     * @param target the resource to build a management link for
     * @return the AEM Assets/Sites/Experience-Fragments management console URL for the resource,
     * or {@code null} if none applies
     */
    protected @Nullable String manageUrl(@Nullable Resource target) {
        if (target != null) {
            final String path = target.getPath();
            if (path.matches("^/content/dam(/.*)?")) {
                return targetUrl(target, "/assets.html");
            } else if (path.matches("^/content/experience-fragments(/.*)?")
                    && (target = containingParent(target, Collections.singletonList(CQ_PAGE))) != null) {
                // Experience Fragments live outside the ordinary site tree the Sites console
                // navigates, so they get their own dedicated console rather than "/sites.html"
                return targetUrl(target, "/aem/experience-fragments.html");
            } else if (path.matches("^/content(/.*)?")
                    && (target = containingParent(target, FOLDER_TYPES)) != null) {
                return targetUrl(target, "/sites.html");
            }
        }
        return null;
    }

    @Override
    public @NotNull Map<String, Action> set(@NotNull final SlingHttpServletRequest request) {
        final Resource target = targetResource(request);
        final Map<String, Action> actions = new LinkedHashMap<>(super.set(request));
        if (platformConfig.runmodes().contains("author")) {
            Optional.ofNullable(editorUrl(target)).ifPresent(editorUrl ->
                    actions.put("edit", new ActionImpl("edit", "pencil-square", "Edit", "_blank",
                            "opens the selected resource for editing") {
                        @Override
                        public @NotNull String link() {
                            return editorUrl;
                        }
                    }));
            Optional.ofNullable(manageUrl(target)).ifPresent(manageUrl ->
                    actions.put("manage", new ActionImpl("manage", "diagram-3", "Manage", "_blank",
                            "shows the selected resource in the appropriate management page") {
                        @Override
                        public @NotNull String link() {
                            return manageUrl;
                        }
                    }));
            // one 'properties' action for both, so that the remembered action of the menu button
            // always shows the properties of what is actually selected
            final String dialogUrl = dialogUrl(target);
            Optional.ofNullable(dialogUrl != null ? dialogUrl : propertiesUrl(target)).ifPresent(propertiesUrl ->
                    actions.put("properties", new ActionImpl("properties", "card-list", "Properties", "_blank",
                            dialogUrl != null ? "opens the edit dialog of the selected component"
                                    : "opens the page properties of the containing page") {
                        @Override
                        public @Nullable String link() {
                            // a component dialog is shown by 'process', the page properties directly
                            return dialogUrl != null ? link(target) : propertiesUrl;
                        }

                        @Override
                        public @NotNull Result<?> process(@NotNull final SlingHttpServletRequest request,
                                                          @NotNull final SlingHttpServletResponse response,
                                                          @NotNull final List<String> selectors) {
                            return componentDialog(browser().manager.requestResource(request));
                        }
                    }));
            if (isPublishTarget(target)) {
                actions.put("activate", new ActionImpl("activate", "cloud-arrow-up", "Activate (tree)", null,
                        "triggers a deep tree activation if a page or folder is selected, on a page content or on an asset the selected resource is activated only",
                        true) {

                    @Override
                    public @Nullable String link() {
                        return link(target);
                    }

                    @Override
                    public @NotNull String method() {
                        return "POST";
                    }

                    @Override
                    public @NotNull Result<?> process(@NotNull final SlingHttpServletRequest request,
                                                      @NotNull final SlingHttpServletResponse response,
                                                      @NotNull final List<String> selectors) {
                        Result<ActionResult> result = new Result<>(HttpServletResponse.SC_NOT_FOUND);
                        final Resource target = browser().manager.requestResource(request);
                        if (target != null) {
                            result = activate(target, isReplicationFolder(target));
                        }
                        return result;
                    }
                });
                actions.put("deactivate", new ActionImpl("deactivate", "cloud-slash", "Deactivate", null,
                        "deactivates the selected resource (implicitly deep)") {

                    @Override
                    public @Nullable String link() {
                        return link(target);
                    }

                    @Override
                    public @NotNull String method() {
                        return "POST";
                    }

                    @Override
                    public @NotNull Result<?> process(@NotNull final SlingHttpServletRequest request,
                                                      @NotNull final SlingHttpServletResponse response,
                                                      @NotNull final List<String> selectors) {
                        Result<ActionResult> result = new Result<>(HttpServletResponse.SC_NOT_FOUND);
                        final Resource target = browser().manager.requestResource(request);
                        if (target != null) {
                            result = deactivate(target);
                        }
                        return result;
                    }
                });
            }
        }
        return actions;
    }

    /**
     * Whether the given resource is a folder or page, and thus eligible for a deep tree activation.
     *
     * @param target the resource to check
     * @return whether the given resource is a folder or page
     */
    protected boolean isReplicationFolder(@NotNull final Resource target) {
        final String primaryType = target.getValueMap().get(JCR_PRIMARY_TYPE, "");
        return FOLDER_TYPES.contains(primaryType);
    }

    /**
     * The JSON result of an activate/deactivate action: the paths that were actually replicated,
     * and an error message if the action failed.
     */
    @Getter
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    protected static class ActionResult {

        private final List<String> targets;
        private final String error;

        /**
         * Creates an action result.
         *
         * @param targets the paths that were actually replicated
         * @param error   an error message, or {@code null} if the action succeeded
         */
        public ActionResult(@Nullable final List<String> targets, @Nullable final String error) {
            this.targets = targets;
            this.error = error;
        }
    }

    /**
     * Activates the given resource, either as a single replication or, if {@code deep}, as a
     * recursive tree activation (see {@link #replicateDeep}).
     *
     * @param target the resource to activate
     * @param deep   whether to recursively activate the resource's subtree
     * @return the JSON result of the activation
     */
    protected Result<ActionResult> activate(@NotNull final Resource target, final boolean deep) {
        Result<ActionResult> result = new Result<>(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        result.setContentType(Common.JSON_TYPE);
        final AemReplicator replicator = replicator();
        if (replicator != null) {
            final List<String> targets = new ArrayList<>();
            try {
                if (deep) {
                    replicateDeep(target, replicator, targets);
                } else {
                    final Resource replicationTarget = replicationTarget(target);
                    replicator.replicate(replicationTarget, true);
                    targets.add(replicationTarget.getPath());
                }
                result = new Result<>(new ActionResult(targets, null), Common.JSON_TYPE);
            } catch (Exception ex) {
                result.setData(new ActionResult(targets, ex.getMessage()));
            }
        }
        return result;
    }

    /**
     * AEM's {@code Replicator} expects the actual content-bearing resource (e.g. a {@code cq:Page}
     * or {@code dam:Asset}) as replication target, never a {@code jcr:content} node directly - the
     * registered {@code ContentBuilder} resolves and bundles the {@code jcr:content} subtree itself
     * once it is given the containing resource's path. Since the browser lets you select any
     * resource, including one arbitrarily deep inside a {@code jcr:content} subtree (e.g. a
     * component, or - with a nested {@code jcr:content} of its own - an asset rendition), this walks
     * all the way up to the repository root and returns the parent of the *outermost*
     * {@code jcr:content} ancestor found, not just the nearest one: for
     * {@code .../asset.jpg/jcr:content/renditions/original/jcr:content}, the nearest {@code
     * jcr:content} belongs to the rendition file ("original") and would yield the wrong target -
     * only the outermost one, belonging to the asset itself, yields the correct replication root.
     *
     * @param resource the selected resource
     * @return the given resource, or the closest actual content-bearing ancestor if {@code resource}
     * is, or is nested inside, a {@code jcr:content} subtree
     */
    protected @NotNull Resource replicationTarget(@NotNull final Resource resource) {
        Resource target = resource;
        for (Resource current = resource; current != null; current = current.getParent()) {
            if (JCR_CONTENT.equals(current.getName())) {
                final Resource parent = current.getParent();
                if (parent != null) {
                    target = parent;
                }
            }
        }
        return target;
    }

    /**
     * Recursively activates a resource and its subtree, adapted from a Groovy console script used
     * for the same purpose: {@code jcr:}/{@code rep:} system nodes are skipped (with their whole
     * subtree) since they are not independently replicable resources and are handled implicitly by
     * their parent's replication; resources matching {@link #deepActivationExcludePatterns} are
     * skipped likewise. A failure on one resource aborts the walk; the paths already collected in
     * {@code targets} up to that point are still reported back by the calling {@link #activate}.
     *
     * @param resource   the resource to activate, together with its subtree
     * @param replicator the replicator to use
     * @param targets    collects the paths that were actually (successfully) activated
     * @throws Exception if the reflective replication call fails
     */
    protected void replicateDeep(@NotNull final Resource resource, @NotNull final AemReplicator replicator,
                                 @NotNull final List<String> targets) throws Exception {
        if (!JCR_SYSTEM_NODE.matcher(resource.getName()).matches()) {
            final String path = resource.getPath();
            for (final Pattern pattern : deepActivationExcludePatterns) {
                if (pattern.matcher(path).matches()) {
                    return;
                }
            }
            replicator.replicate(resource, true);
            targets.add(path);
            for (final Resource child : resource.getChildren()) {
                replicateDeep(child, replicator, targets);
            }
        }
    }

    /**
     * Deactivates the given resource (never recursive, unlike {@link #activate}).
     *
     * @param target the resource to deactivate
     * @return the JSON result of the deactivation
     */
    protected Result<ActionResult> deactivate(@NotNull final Resource target) {
        Result<ActionResult> result = new Result<>(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        result.setContentType(Common.JSON_TYPE);
        final AemReplicator replicator = replicator();
        if (replicator != null) {
            final Resource replicationTarget = replicationTarget(target);
            try {
                replicator.replicate(replicationTarget, false);
                result = new Result<>(new ActionResult(List.of(replicationTarget.getPath()), null), Common.JSON_TYPE);
            } catch (Exception ex) {
                result.setData(new ActionResult(Collections.emptyList(), ex.getMessage()));
            }
        }
        return result;
    }

    /**
     * A minimal reflective facade for the AEM {@code com.day.cq.replication.Replicator} service, used
     * to trigger activation/deactivation without a compile-time (or even an OSGi {@code Import-Package})
     * dependency on the AEM replication API: the {@code ReplicationActionType} class is loaded via the
     * service object's own classloader (the AEM core bundle, which of course exports it) rather than
     * this bundle's, so this bundle never needs to import {@code com.day.cq.replication} itself - it
     * stays fully optional and plain-Sling-compatible.
     */
    protected static class AemReplicator {

        /** the fully qualified class name of the AEM {@code Replicator} service */
        public static final String SERVICE_CLASS = "com.day.cq.replication.Replicator";
        /** the fully qualified class name of AEM's replication action type */
        public static final String TYPE_CLASS = "com.day.cq.replication.ReplicationActionType";

        private final Object service;
        private final Method replicateMethod;
        private final Object activateType;
        private final Object deactivateType;

        /**
         * Reflectively resolves the {@code replicate} method and the activate/deactivate type
         * constants against the given service instance's own classloader.
         *
         * @param service the AEM {@code Replicator} service instance
         * @throws ReflectiveOperationException if the AEM replication API does not have the
         *                                      expected shape
         */
        public AemReplicator(@NotNull final Object service) throws ReflectiveOperationException {
            this.service = service;
            final Class<?> serviceClass = service.getClass();
            final Class<?> typeClass = serviceClass.getClassLoader().loadClass(TYPE_CLASS);
            this.activateType = typeClass.getField("ACTIVATE").get(null);
            this.deactivateType = typeClass.getField("DEACTIVATE").get(null);
            this.replicateMethod = serviceClass.getMethod("replicate", Session.class, typeClass, String.class);
        }

        /**
         * Replicates (activates or deactivates) the given resource.
         *
         * @param target   the resource to replicate
         * @param activate {@code true} to activate, {@code false} to deactivate
         * @throws Exception if the reflective {@code replicate} call fails
         */
        public void replicate(@NotNull final Resource target, final boolean activate) throws Exception {
            replicateMethod.invoke(service, target.getResourceResolver().adaptTo(Session.class),
                    activate ? activateType : deactivateType, target.getPath());
        }
    }

    /**
     * The reflective facade of the AEM replication service.
     *
     * @return the replicator facade, or {@code null} if the AEM replication service is not available
     */
    protected @Nullable AemReplicator replicator() {
        final ServiceReference<?> reference = bundleContext.getServiceReference(AemReplicator.SERVICE_CLASS);
        if (reference != null) {
            final Object service = bundleContext.getService(reference);
            if (service != null) {
                try {
                    return new AemReplicator(service);
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
        return null;
    }
}
