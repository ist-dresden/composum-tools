# Release Notes

## 1.6.1

### Upgrading from 1.6.0

**The setting `anonymousAllowed` is gone.** If you have set it, replace it with an access rule of
`com.composum.sling.tools.impl.Server`, otherwise anonymous requests are rejected again:

```json
"accessRules": ["tools=everyone"]
```

### Access control

- `anonymous` is now a principal like any other in `accessRules`, `everyone` includes it. Without a
  matching rule only authenticated users have access; anonymous users can only read.
- With such a rule anonymous users can also use the Package Manager, User Manager and Console where
  these are activated. Exclude them with a rule of their own, e.g. `console=administrators`, if
  you do not want that; the Console output is not filtered by JCR ACLs.

See [Access control](README.md#access-control) for details.

### Fixes

- The Dashboard is no longer empty for anonymous users: its tiles, including those of your own
  widgets, are shown where the access rules permit them.

## 1.6.0

### Upgrading from 1.5.0

Please check these changes before you deploy.

- **Anonymous requests are rejected by default.** If you use the tools without a login, typically
  on an AEM Publish instance, set `anonymousAllowed` to `true` in the configuration of
  `com.composum.sling.tools.impl.Server` for those environments. Anonymous access is read-only and
  limited to the Browser and the Dashboard.
- **Activate and Deactivate are `POST` requests now.** On AEM the CSRF client libraries have to be
  configured as `systemClientlibs`, see the [example configuration](aem/examples/config). The
  editing features need them as well.
- **Custom extensions:** `Manager` and `ChangesService` have a new method `isPermitted`, own
  implementations have to add it. An action which declares a `method()` is only executed for a
  request with that method.

### New action on AEM author instances

- **Properties** opens the edit dialog of the selected component instance directly, including
  dialogs inherited from the component's super types. Without a component dialog it opens the page
  properties of the page the selected resource belongs to.
- The dialog saves directly to the repository, not into the pending changes; the Browser reloads
  its views after saving.

### Access control

- New `accessRules` setting to restrict the tools as a whole, single pages, browser tools and
  views, actions and console views to users and groups. Features a user may not use are not shown.
  Without rules every authenticated user can use the tools, limited by the JCR ACLs as before.
- New `anonymousAllowed` setting (default `false`).
- A hardened example configuration for AEM in
  [`aem/examples/config/hardened`](aem/examples/config/hardened).

See [Access control](README.md#access-control) for details.

### Fixes

- On AEM, a CSRF token which expired in a tab left open or in the background no longer makes
  actions and editing dialogs fail.
- With pending changes, the Browser now also shows what has been saved by others meanwhile.
- The AEM analyser no longer reports unversioned package imports (`bundle-unversioned-packages`)
  for the Jackrabbit and FileVault packages of the AEM bundle.

### Other

- The API documentation (Javadoc) is complete.
