package com.composum.sling.tools;

import org.apache.jackrabbit.api.security.user.Authorizable;
import org.apache.jackrabbit.api.security.user.Group;
import org.apache.jackrabbit.api.security.user.UserManager;
import org.apache.sling.api.SlingHttpServletRequest;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.jcr.RepositoryException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Restrictions of the tools' features to users and groups, configured as {@code key=principal,...}
 * entries. The keys form a hierarchy separated by '/' below the implicit root {@value #ROOT}: a
 * feature is permitted only if the rules of the root, of every parent and of its own key permit it.
 * A level without a rule restricts nothing; a rule without any principal blocks everybody.
 * <p>
 * {@value #ANONYMOUS} is a principal like any other, with one difference: without any applicable
 * rule only authenticated users have access, an anonymous user needs a rule which grants it
 * ({@link #grants}). As usual in a JCR, {@value #EVERYONE} includes the anonymous user.
 */
public class AccessRules {

    private static final Logger LOG = LoggerFactory.getLogger(AccessRules.class);

    /** the key of the rule which applies to all features */
    public static final String ROOT = "tools";

    /** the user id of a request without authentication */
    public static final String ANONYMOUS = "anonymous";

    /** the group every user belongs to, the anonymous user included */
    public static final String EVERYONE = "everyone";

    private static final String PRINCIPALS_ATTRIBUTE = AccessRules.class.getName() + "#principals";

    private final Map<String, Set<String>> rules = new HashMap<>();

    /**
     * Parses the configured rules; entries of the same key are combined.
     *
     * @param config the {@code key=principal,...} entries
     */
    public AccessRules(@Nullable final String[] config) {
        if (config != null) {
            for (final String entry : config) {
                if (entry == null || entry.trim().isEmpty()) {
                    continue;
                }
                final int delimiter = entry.indexOf('=');
                if (delimiter < 1) {
                    LOG.error("access rule ignored, expected 'key=principal,...': '{}'", entry);
                    continue;
                }
                final Set<String> principals = rules.computeIfAbsent(
                        entry.substring(0, delimiter).trim(), key -> new HashSet<>());
                Arrays.stream(entry.substring(delimiter + 1).split(","))
                        .map(String::trim).filter(name -> !name.isEmpty())
                        .forEach(principals::add);
            }
        }
    }

    /**
     * Checks the rules of a feature key and of all its parents.
     *
     * @param key        the feature key, e.g. {@code browser/query}
     * @param principals the user id and group ids of the user, only asked for if a rule applies
     * @return whether the feature is permitted
     */
    public boolean permits(@NotNull final String key, @NotNull final Supplier<Set<String>> principals) {
        if (!permitsLevel(ROOT, principals)) {
            return false;
        }
        for (int end = key.indexOf('/'); end >= 0; end = key.indexOf('/', end + 1)) {
            if (!permitsLevel(key.substring(0, end), principals)) {
                return false;
            }
        }
        return permitsLevel(key, principals);
    }

    /**
     * Like {@link #permits}, but not by default: at least one rule has to apply to the key.
     *
     * @param key        the feature key
     * @param principals the user id and group ids of the user
     * @return whether a rule applies and all applicable rules permit the feature
     */
    public boolean grants(@NotNull final String key, @NotNull final Supplier<Set<String>> principals) {
        return isRestricted(key) && permits(key, principals);
    }

    private boolean isRestricted(@NotNull final String key) {
        for (int end = key.indexOf('/'); end >= 0; end = key.indexOf('/', end + 1)) {
            if (rules.containsKey(key.substring(0, end))) {
                return true;
            }
        }
        return rules.containsKey(ROOT) || rules.containsKey(key);
    }

    private boolean permitsLevel(@NotNull final String key, @NotNull final Supplier<Set<String>> principals) {
        final Set<String> allowed = rules.get(key);
        return allowed == null || principals.get().stream().anyMatch(allowed::contains);
    }

    /**
     * Checks for a request without authentication.
     *
     * @param request the current request
     * @return whether the request's user is anonymous
     */
    public static boolean isAnonymous(@NotNull final SlingHttpServletRequest request) {
        final String userId = request.getResourceResolver().getUserID();
        return userId == null || ANONYMOUS.equals(userId);
    }

    /**
     * The names a rule can match for the request's user: the user id and the ids of all groups the
     * user is a member of (as far as readable by the user). Determined once per request.
     *
     * @param request the current request
     * @return the user id and group ids
     */
    @SuppressWarnings("unchecked")
    public static @NotNull Set<String> principalsOf(@NotNull final SlingHttpServletRequest request) {
        Set<String> principals = (Set<String>) request.getAttribute(PRINCIPALS_ATTRIBUTE);
        if (principals == null) {
            principals = new HashSet<>();
            final String userId = request.getResourceResolver().getUserID();
            principals.add(userId != null ? userId : ANONYMOUS);
            principals.add(EVERYONE); // every user, even if the group is not readable
            final UserManager userManager = request.getResourceResolver().adaptTo(UserManager.class);
            if (userManager != null && userId != null) {
                try {
                    final Authorizable user = userManager.getAuthorizable(userId);
                    if (user != null) {
                        principals.add(user.getID());
                        for (final Iterator<Group> groups = user.memberOf(); groups.hasNext(); ) {
                            principals.add(groups.next().getID());
                        }
                    }
                } catch (RepositoryException ex) {
                    LOG.warn("cannot determine the groups of '{}': {}", userId, ex.toString());
                }
            }
            request.setAttribute(PRINCIPALS_ATTRIBUTE, principals);
        }
        return principals;
    }
}
