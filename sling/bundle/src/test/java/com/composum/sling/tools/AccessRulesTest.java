package com.composum.sling.tools;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AccessRulesTest {

    private static boolean permits(AccessRules rules, String key, String... principals) {
        return rules.permits(key, () -> Set.of(principals));
    }

    @Test
    public void noRulesPermitEverything() {
        assertTrue(permits(new AccessRules(new String[0]), "browser/query", "jane"));
        assertTrue(permits(new AccessRules(null), "packages", "jane"));
    }

    @Test
    public void everyLevelMustPermit() {
        AccessRules rules = new AccessRules(new String[]{
                "tools=developers, admins", "browser/query=admins"});
        assertTrue(permits(rules, "browser", "jane", "developers"));
        assertFalse(permits(rules, "browser/query", "jane", "developers"));
        assertTrue(permits(rules, "browser/query", "joe", "admins"));
        assertFalse(permits(rules, "browser", "guest"));
    }

    @Test
    public void aParentRuleRestrictsItsChildren() {
        AccessRules rules = new AccessRules(new String[]{"browser/action=publishers"});
        assertFalse(permits(rules, "browser/action/activate", "jane"));
        assertTrue(permits(rules, "browser/action/activate", "publishers"));
        assertTrue(permits(rules, "browser/json", "jane"));
    }

    @Test
    public void aRuleWithoutPrincipalsBlocks() {
        assertFalse(permits(new AccessRules(new String[]{"packages="}), "packages", "admin"));
    }

    @Test
    public void anonymousNeedsAGrant() {
        AccessRules none = new AccessRules(null);
        assertFalse(none.grants("browser", () -> Set.of("anonymous", "everyone")));
        AccessRules rules = new AccessRules(new String[]{"browser=everyone", "browser/query=admins"});
        assertTrue(rules.grants("browser", () -> Set.of("anonymous", "everyone")));
        assertTrue(rules.grants("browser/json", () -> Set.of("anonymous", "everyone")));
        assertFalse(rules.grants("browser/query", () -> Set.of("anonymous", "everyone")));
        assertFalse(rules.grants("dashboard", () -> Set.of("anonymous", "everyone")));
    }

    @Test
    public void entriesOfOneKeyAreCombined() {
        AccessRules rules = new AccessRules(new String[]{"packages=jane", "packages=joe", "", "invalid"});
        assertTrue(permits(rules, "packages", "jane"));
        assertTrue(permits(rules, "packages", "joe"));
        assertFalse(permits(rules, "packages", "jim"));
    }
}
