# Composum Tools

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

A lightweight, dependency-minimal framework for building a customizable set of maintenance and
development tools for an Apache Sling or AEM (incl. AEM as a Cloud Service) instance — a JCR
resource browser, a Felix Web Console proxy, and a tile-based dashboard to arrange them on.
Changes per version are listed in the [release notes](release-notes.md).

![Browser screenshot](docs/images/browser.png)
*JCR browser with properties view and query tool*

## Background

Composum Tools is a from-scratch, purpose-built successor to two older, independently maintained
projects:

- the full [Composum Nodes](https://github.com/ist-dresden/composum-nodes) JCR browser. Its
  package manager and user manager *have* been migrated — see
  [Package Manager](#package-manager) and [User Manager](#user-manager) below. The remaining gap
  is Nodes' ACL editor (browsing/editing `rep:policy` access control lists directly); it may be
  added later, plausibly as a Browser `View` on the User Manager's own selected authorizable
  rather than as a separate page, but nothing is settled yet — Nodes' Groovy console is not
  planned to be migrated at all (a Sling instance can already run Groovy scripts through other
  means, and shipping a remote code execution surface as an opt-in default felt like the wrong
  trade-off for this project).
- the more lightweight [Composum Dashboard](https://github.com/ist-dresden/composum-dashboard),
  an earlier attempt at replacing Nodes with a tile-based framework for arranging a small set of
  read-only tools.

Both projects are being **replaced** by `tools`. The goals of the rewrite are:

- **Less maintenance** — one small codebase with a minimal installation and repository footprint.
- **Fewer dependencies** — built against a minimal Sling API surface plus Jackson (already part
  of both the AEM and the plain Sling Starter feature set); no Gson (no longer supported on AEM),
  no JCR content package for the UI itself — the whole UI is plain Java/OSGi bundle code.
- **Only what is actually used** — instead of porting every feature of Nodes/Dashboard, `tools`
  implements only the subset that is genuinely needed here: browsing/inspecting resources,
  running queries, exporting results, a staged (CRXDE-like) editing capability, and a couple of
  read-only Felix Console views.

If a feature you relied on in Nodes or Dashboard is missing here, that is intentional — please
raise it so it can be added deliberately, rather than carried forward "just in case".

## Features

### Browser

A JCR/Sling resource browser: a tree on the left (`.browser.tree.json`), a set of pluggable
**tools** above it, and a set of pluggable **views** plus **actions** on the right for the
selected resource.

**Tools** (left-hand panel):

- **Favorites** — a configurable, regex-driven set of quick-access root paths (e.g. `/content`,
  `/conf`, `/apps`), plus a "recently visited" history.
- **Query** — runs JCR-SQL2 or XPath queries (with a configurable list of query templates),
  shows the results as a table, and offers **streaming JSON and CSV export** with configurable
  CSV columns.

**Views** (per-resource detail tabs):

- **Properties** — full property listing of the selected resource, including binary download of
  `jcr:data`.
- **Display** — renders the resource directly in an iframe; on AEM author instances this adds
  `wcmmode=disabled` and an authoring parameters panel.
- **JSON** / **XML** — a recursive dump of the resource subtree, with an optional "source mode"
  that hides repository noise (`jcr:uuid`, `jcr:created`, `cq:lastReplicated*`, ...).
- **CA Config** — shows resolved Sling Context-Aware Configuration values for the selected
  resource, restricted to a configurable set of configuration types.

**Actions**: *View* (open in a new tab) everywhere; on AEM author instances additionally:

- *Edit* — the page or Content Fragment editor, or the asset details view for a plain binary asset.
- *Manage* — the Assets, Sites or Experience Fragments console, whichever applies to the selected
  resource.
- *Properties* — the edit dialog of the selected component instance, opened on its own, otherwise
  the page properties of the containing page. The dialog saves directly to the repository, not
  into the pending changes (see below); the Browser reloads its views afterwards.
- *Activate*/*Deactivate* — replication; a folder or page activates its whole subtree, an asset or
  page content resource only itself.

Which actions a user sees can be restricted, see [Access control](#access-control).

**Editing (Changes)** — an optional, CRXDE-like staged editing capability layered onto the
Browser (module `com.composum.sling.changes`, its own opt-in component — see
[Activation: opt-in by design](#activation-opt-in-by-design)): Create Node (including an
`nt:file` with an upload), Delete Node, Move/Rename (with an optional "adjust path references"
step, scoped to a search root, when a `ReferencesService` is bound), Copy/Paste Node, and Change
Property (add/edit/rename/remove, single- or multi-value, types String/Long/Double/Boolean/Date/
Binary). Every change is staged per HTTP session rather than written immediately — a navbar badge
shows the pending count, and a **Commit All**/**Revert All** dialog applies or discards the whole
batch at once, the same mental model as CRXDE Lite's pending-changes tray. `Browser` binds this
capability optionally and falls back to read-only browsing if it is not activated.

A pasted node is a new node, not a clone: it gets its own identity, carries no replication status
and no access control or CUG policies of its source. The tree and the **Properties**, **JSON** and
**XML** views show your pending changes; **Display**, **CA Config** and **Query** show the saved
state until you commit.

### Dashboard

A single overview page (`Page`/`Tile` widgets) listing all enabled tools which the current user
may use as tiles, each linking to its detail page. Every module below contributes its own widget
automatically once enabled.
**Requires an OSGi configuration to activate** — see
[Activation: opt-in by design](#activation-opt-in-by-design) below.

### Package Manager

Browses, installs, uninstalls and deletes FileVault content packages — a tree on the left
(group/name/version), the selected package's details and actions on the right; selecting a
group or name folder instead of a version shows every package nested under it, with a **Purge
Old Versions** action that deletes every version except the latest of each package found there.
Requires FileVault (`org.apache.jackrabbit.vault`) to actually be installed; the component simply
does not activate otherwise, and installs no extra dependency footprint of its own beyond the
(optional, `provided`) compile-time API. **Also requires an OSGi configuration to activate** —
see [Activation: opt-in by design](#activation-opt-in-by-design) below; this matters in
particular here, since a package manager rarely makes sense on e.g. a Publish instance. Two
backends, switched with a mode toggle (`?mode=jcr|registry`, a full page reload — there is no
live in-place switch):

- **JCR mode** (default) — the classic, single-source `JcrPackageManager` (`/etc/packages`).
  Supports the full lifecycle: **Create**, **Upload**, **Edit** (description, AC handling,
  dependencies, replaces, provider info, requires-restart/-root), **Filters** (workspace filter
  roots, one `/path` or `/path;importMode` per line — order is filter order), **Install**,
  **Uninstall**, **Build** (assemble the package from its filter), **Coverage** (dumps every
  repository path the filter would touch), **Download**, **Delete**.
- **Registry mode** — every bound FileVault `PackageRegistry` OSGi service (merged into one
  tree). The SPI is read/install/uninstall/remove only, so **Create/Upload/Edit/Filters/Build**
  are not available here — only **Install**/**Uninstall**, **Download**, **Delete**.

Install/uninstall/build run **synchronously** on the request thread — there is deliberately no
async job queue and no persisted audit trail or install history; the operation's log is only
ever returned in the HTTP response of the request that triggered it.

A **CRX Package Manager compatibility endpoint** (`POST .packages.service.html`) reimplements the
classic `/crx/packmgr/service.jsp` wire protocol (`cmd=ls|rm|build|uninst`, or upload+install when
a `file` is posted without a `cmd`) for Maven deployment tooling (`content-package-maven-plugin`
and forks) that still speaks it — point such a plugin's `serviceURL` here.

Dialogs (Create/Upload/Edit/Filters/Install/Uninstall/Build/Purge confirmations) use a small,
generic, reusable client-side framework (`CPM.Dialog` / `DialogForm` in `sling/tools/script.js`,
not specific to the Package Manager): a dialog's HTML fragment is fetched on demand when it is
opened and removed from the DOM again once it is closed (cancelled or successfully submitted) —
no dialog markup is ever left lingering in the page.

### User Manager

Browses and manages Jackrabbit users, system users and groups under `/home` — a three-root,
alphabetically sorted tree (**Users**, **System** — a plain `/home/users/system` subfolder broken
out into its own root so a large user base isn't dominated by service accounts, and **Groups**),
the selected authorizable's details and actions on the right. **Requires an OSGi configuration to
activate** — see [Activation: opt-in by design](#activation-opt-in-by-design) below.

The detail panel is visually modeled on the Browser's own tab-row-plus-action-toolbar header, with
its own fixed, type-varying set of tabs:

- **Principal** — id/path/principal/type/status, plus any `profile` child-node properties (a
  generic name/value editor — `profile` has no fixed schema, so this is not a fixed
  givenName/familyName/email form) via the **Change Profile** action.
- **Groups** (users) / **Members** (groups) — declared membership, with **Add to Group**/**Add
  Member** actions (only shown while that tab is active) and a per-row **Remove**.
- **Affected Paths** — lazily loaded (only fetched once actually opened, since it is a full ACL
  scan): every repository path where an ACL grants or denies a privilege to this authorizable's
  own principal *or* to any group it (declaratively or transitively) belongs to, as a
  Principal/Path/Rule table. Both the Principal and Path cells are themselves navigable — to that
  principal's own detail view, or to the Browser at that path.

A permanently visible, two-field search bar (name pattern / affected-path pattern, both accepting
`*`/`?` wildcards) renders results in the same Principal/Path/Rule shape: a name pattern alone (or
combined with a path pattern, a genuine AND on the same principal — no group inheritance, to stay
clearly distinct from the path-only mode) searches by identity; a path pattern alone searches by
"who has rights here at all", across every principal repository-wide, whichever kind of
authorizable it turns out to be.

A "Changes" dropdown above the tree offers **Create User**/**Create System User**/**Create
Group** (no selection needed) and **Delete** (whatever is currently selected) — mirroring the
Browser's own node-toolbar dropdown, both in look and in relying entirely on the server to reject
an invalid target (nothing selected yet, a folder, or a protected id like `admin`/`anonymous`)
rather than pre-filtering what the button does client-side. **Enable**/**Disable** and **Change
Password** stay in the Principal tab's own action toolbar, since — unlike Delete — they only ever
make sense while that tab's own detail is already being looked at.

### Console (AEM only)

Embeds selected read-only [Felix Web Console](https://felix.apache.org/documentation/subprojects/apache-felix-web-console.html)
plugins (Requests, JCR Resolver, Servlet Resolver) inside the tools UI, rewriting their internal
resource/content links so they work without direct access to `/system/console` — useful on
AEMaaCS, where that console is not reachable. **Requires an OSGi configuration to activate** —
see [Activation: opt-in by design](#activation-opt-in-by-design) below. The console output is not
filtered by JCR ACLs; restrict who may see it with a `console` rule, see
[Access control](#access-control).

## Getting started

### Module layout

```
tools/
├── sling/
│   ├── bundle/    the core framework + Dashboard + Browser + Changes (works on plain Sling and on AEM)
│   └── package/    a content package wrapping the sling/bundle, for package-manager based installs
└── aem/
    ├── bundle/    AEM-specific extensions (author-only AEM actions, Felix Console proxy,
    │              AEM-aware Display view and platform config) — depends on sling/bundle
    └── package/    a content package wrapping the aem/bundle
```

Every module is a plain OSGi bundle; there is no JCR content to install for the UI itself, so a
`bundle` module deployed to a running instance is enough to use the tools. The `package` modules
exist only for environments where content-package based deployment (rather than direct bundle
install) is the required workflow. The AEM bundle already embeds the Sling bundle, so for an
AEM installation only that single bundle needs to be deployed.

### Building

```bash
mvn clean install
```

Deploy directly to a running instance during development (adjust host/port via the usual
`sling.host`/`sling.port` properties if needed):

```bash
# plain Sling instance
mvn -pl sling/bundle -am -P installBundleSling install

# AEM author instance
mvn -pl aem/bundle -am -P installBundleAEM install

# AEM publish instance
mvn -pl aem/bundle -am -P installBundleAEMPublish install
```

Publishing a release to Maven Central uses the `deploy-central` profile (see `pom.xml`).

### Usage

Once the bundle(s) are active, log in and open (default servlet path `/apps/cpm/tools`,
configurable):

| URL | Page |
|---|---|
| `/apps/cpm/tools.dashboard.html` | Dashboard overview |
| `/apps/cpm/tools.browser.html` | JCR Browser |
| `/apps/cpm/tools.packages.html` | Package Manager |
| `/apps/cpm/tools.users.html` | User Manager |
| `/apps/cpm/tools.console.html` | Felix Console proxy (AEM only) |

## Configuration & customization

Every building block (`Dashboard`, `Browser`, `Changes`, `Favorites`, `Query`, each `View`,
`DefaultActions` / `AemActions`, each `ConsoleProxy`, ...) is a separate OSGi component with its own
`@ObjectClassDefinition`, configurable per environment (author/publish/dev/...) through the usual
OSGi configuration mechanism.

### Activation: opt-in by design

**`Browser` is the only top-level page that activates on its own**, with no OSGi configuration
present at all — it is the part of the toolset that is virtually always wanted, so there is
deliberately no extra step between deploying the bundle and being able to use it (for logged-in
users, see [Access control](#access-control)).

**Every other top-level page — `Dashboard`, `PackageManager`, `UserManager`, and `Console` (AEM
only) — requires an explicit OSGi configuration to activate**
(`configurationPolicy = ConfigurationPolicy.REQUIRE`); without one, the component simply does not
start, and its page/tile/proxy is not registered anywhere. An **empty configuration (`{}`) is
enough** — this is not about setting any particular value, it is a deliberate per-instance
opt-in: which of these makes sense varies by environment (a package manager, in particular, is
rarely wanted on a Publish instance), so the decision is left to whoever configures each
instance rather than being made once for every deployment. Create the configuration via the
usual OSGi config mechanism (`/system/console/configMgr`, a `.cfg.json` file, a Sling
`ConfigurationAdmin` factory, ...) under the component's PID (e.g.
`com.composum.sling.packages.PackageManager`).

`Changes` (the Browser's editing capability) follows the same `ConfigurationPolicy.REQUIRE`
opt-in pattern, even though it is not a top-level page itself — without a configuration for
`com.composum.sling.changes.Changes`, the component simply never activates, `Browser`'s optional
reference to it stays unbound, and the Browser falls back to plain read-only browsing with none
of the Create/Delete/Move/Change-Property dialogs shown at all.

### Access control

Without any configuration the tools are available to **every authenticated user**, limited by
that user's JCR ACLs, and **not to anonymous requests** (they get a `404`). Both are changed with
one setting, `accessRules` of `com.composum.sling.tools.impl.Server`:

```json
{
  "accessRules": [
    "tools=administrators,admin,developers",
    "packages=administrators,admin",
    "browser/query=administrators,admin",
    "browser/action/activate=administrators,admin,publishers",
    "browser/action/deactivate=administrators,admin,publishers"
  ]
}
```

#### Access rules

`accessRules` entries have the form `key=principal,principal` with user or group ids. A feature
is available only if the rules of `tools`, of every parent and of its own key match; a level
without a rule restricts nothing, a rule without principals (`packages=`) blocks everybody.
Features a user may not use are not shown.

| Key | Restricts |
|---|---|
| `tools` | everything |
| `browser`, `dashboard`, `packages`, `users`, `console` | the page of that name |
| `changes` | the editing capability of the Browser |
| `settings` | the settings tile of the Dashboard |
| `browser/<key>` | a browser tool or view: `favorites`, `query`, `properties`, `display`, `json`, `xml`, `cac` |
| `browser/action`, `browser/action/<key>` | all actions, or one of `view`, `edit`, `manage`, `properties`, `activate`, `deactivate` |
| `console/<key>` | a console view: `requests`, `resolver`, `servlets` |

The `writePrincipals` of `Changes`, `PackageManager` and `UserManager` apply in addition, to
narrow down who may modify. Group rules need the user's session to be able to read the group
memberships; verify them with a non-admin user.

#### Anonymous access

`anonymous` is a principal like any other, with one difference: without a matching rule only
authenticated users have access. An anonymous request is served only if at least one rule applies
to the feature and all applicable rules name `anonymous` or `everyone` (which includes it). It can
only read (`GET`); editing and replication stay closed whatever the rules say.

```json
"accessRules": [
  "tools=everyone",
  "packages=administrators,admin"
]
```

This opens the Browser and the Dashboard with all its tiles to everybody and keeps the Package
Manager closed for anonymous users. Note that `tools=everyone` also opens User Manager and Console
where they are activated, and the Console output is not filtered by ACLs: exclude them with a rule
of their own. Check what your widgets show before you open them.

This is the only way to use the tools on an AEMaaCS Publish instance, where there is no login.
Configure it per environment (e.g. `config.publish.dev`), and note that the dispatcher has to let
the servlet path through, too.

"Authenticated" is not "trusted": on a Publish instance with customer logins every customer could
open the Browser, if the dispatcher lets the path through. Restrict `tools` there.

#### AEM specifics

*Activate*/*Deactivate* are `POST` requests and need AEM's CSRF client libraries, see
`systemClientlibs` in the [example configuration](aem/examples/config). A stricter starting point
is [`aem/examples/config/hardened`](aem/examples/config/hardened).

### Common settings

The most commonly adjusted settings, once a component is active:

- **Enable/disable** a whole module: `Browser.Config#tools()` / `Browser.Config#views()` — empty
  means "all enabled", otherwise only the listed keys are active. Same pattern (`enabled()`) on
  `Dashboard`, `ConsoleProxy` implementations, etc.
- **Access restrictions**: `Server.Config#allowedPathPatterns()` / `disabledPathPatterns()` and
  `allowedPropertyPatterns()` / `disabledPropertyPatterns()` — regex allow/deny lists applied
  repository-wide, before any view or export renders a resource or property.
- **Favorites**: `Browser.Config#favorites()` — `label=regex` pairs.
- **Query templates & CSV export columns**: `Browser.Config#queryTemplates()` and
  `Browser.Config#queryCsvProperties()` (the latter as `column[=candidate1|candidate2|...]`,
  first matching property wins).
- **Exposed CA configurations**: `Browser.Config#caConfigurations()`.
- **JSON/XML "source mode" noise filters**: `JsonView.Config#nonSourceProperties()` /
  `nonSourceMixins()` (and the equivalent on `XmlView`).
- **Package Manager write access**: `PackageManager.Config#writeEnabled()` — `false` makes it a
  read-only browser/installer-of-nothing (Create/Upload/Edit/Filters/Install/Uninstall/Build/
  Delete all return `403`, listing/viewing/downloading/coverage stay available).
- **Changes write access**: `Changes.Config#writeEnabled()` (a runtime pause independent of the
  component's own OSGi-activation opt-in) and `Changes.Config#writePrincipals()` — restricts who
  may create/delete/move/edit content through the Browser to specific users/groups, empty meaning
  every user.
- **User Manager write access**: `UserManager.Config#writeEnabled()` and
  `UserManager.Config#writePrincipals()` — same two-layer pattern as `Changes`/`PackageManager`
  above (a runtime pause plus an optional user/group allow-list), applied to
  create/delete/enable/disable/password/profile/group-membership operations; actual enforcement
  otherwise relies entirely on the JCR session's own ACLs.

### Extending

For extension beyond configuration — a new tool, view, action set or console proxy — implement
the relevant small interface (`Tool`, `View`, `Actions`, `ConsoleProxy`) as its own OSGi
component; it registers itself with the framework via `PluginSet#attach()`/`#detach()` in its
`@Activate`/`@Deactivate` methods, exactly like the built-in ones (see e.g.
[`Favorites`](sling/bundle/src/main/java/com/composum/sling/browser/tool/Favorites.java) or
[`JsonView`](sling/bundle/src/main/java/com/composum/sling/browser/view/JsonView.java) as a
template). A whole new top-level page (its own `ToolsPlugin`, like Browser/Dashboard/Package
Manager) is the same idea one level up — see
[`PackageManager`](sling/bundle/src/main/java/com/composum/sling/packages/PackageManager.java)
as the most recently added example, including how it gates its own optional dependency
(`Packaging`/FileVault) via a plain mandatory `@Reference`.

Note that all HTML templates and static assets (JS/CSS/icons) are plain Java classpath resources
bundled *inside* the OSGi bundle — there is deliberately no JCR content package backing the UI.
Visual/markup customization therefore means adjusting the bundle sources (e.g. in a fork or a
downstream module providing overriding components), not overlaying content under `/apps`.

## License

MIT — see [`LICENSE`](LICENSE).

## See also

- [Composum Nodes](https://github.com/ist-dresden/composum-nodes) — the full-featured JCR
  browser this project's Browser is a reduced, purpose-built alternative to.
- [Composum Dashboard](https://github.com/ist-dresden/composum-dashboard) — the tile-based
  framework this project's Dashboard is a reduced, purpose-built alternative to.
