# The server part

`java/` and `resources/` are the server of [Lyn Java](https://github.com/lynjsx/lyn-java), tag **v0.8.0**: HTTP, routing,
sessions, database, queue, schedule, cache, mail, live updates, Studio and Lyn Admin. Lyn Kotlin has its own compiler,
command and public API in `../src`, and uses these files with as few changes as possible.

To take over a newer version: `./update.sh PATH-TO-A-CHECKOUT-OF-LYN-JAVA v0.8.0 v0.8.1`. The script changes the names
in `names.sed` (file extensions, the framework's name), merges what is new into each file and says where the two
disagree. Then run `make test`, and write the new tag here.

## Left out

`compiler/Bdd`, `Flow`, `JavaEmitter`, `JavaToJs` and `JsxParser` (the compiler of `.lynj`), `lsp/` (the language server),
`integration/` (servlets and Spring).

## Added

| File | What for |
| --- | --- |
| `compiler/HostCompiler.java` | The compiler, found with `ServiceLoader`; a built app has none |
| `runtime/HostValues.java` | How values of the app's language become JSON and arguments |

## Changed

| File | What |
| --- | --- |
| `compiler/Analyzer`, `JsEmitter`, `FileCompiler`, `JsxAst` | Only the descriptions of a compiled file are left, serializable for a built app |
| `LynProject` | Compiles with `HostCompiler`; source maps for the developer's own browser; two pages or endpoints at one address are an error; can be written into a built app and read from it; `.lynk`, `.lkot`, `.kt` |
| `runtime/Page` | The title of a page wins over the one of its layout |
| `runtime/ServerRegistry` | Arguments and answers go through `HostValues` |
| `runtime/BrowserRuntime` | The runtime comes from `runtime/dist`, with `kotlin.js` |
| `runtime/LynNode`, `LynBase`, `SelectOptions`, `LynSourceMap`, `json/LynJson` | Open for the Kotlin side; Kotlin's own kinds of values |
| `http/LynApp` | `app/AppSetup.kt` is the bootstrap and runs once the database is there; jobs of an app are kept in `.lyn-queue`; `Page.header()` in server functions and endpoints; 405 with `Allow` |
| `cli/LynCli` | Without `new`, `make:*`, `compile`, `lsp`, `help` and `version`, which `../src` has; `--prod` refuses to start without an `APP_KEY` |
| `ui/CrudScaffold`, `ui/UiKit`, `ui/RemoteRegistry`, `resources/.../ui` | Pages, components and migrations in Kotlin |
| `studio/PortInfo`, `resources/.../admin-docs.json` | Names, texts and samples of Lyn Kotlin |
| `studio/Attributes`, `StudioActivity`, `LynStudio`, `ComponentGraph`, `studio/DemoRules`, `AdminRegistry` | Signatures as Kotlin writes them; the class that starts a scheduled task; no `jobId` beside the `id` of a failed job; `AdminMeta` can be written into a built app |
| `LynConfig` | The version |

`resources/dev/lyn/studio/ui` holds the pages that all ports of Lyn share. They are never edited here; `tests/studio.mjs`
compares them with their checksums.
