# Commands and settings

`lynk help` lists all commands. A folder can stand behind each; without one it is the current folder.

| | |
| --- | --- |
| `lynk new my-app` | A new app: also `--minimal`, `--api`, `--saas`, and `--ext=lkot` for files that end in `.lkot` |
| `lynk dev` | Serves the app with Studio, compiles what you change and shows it. `--port=8080` |
| `lynk serve` | Serves it. With `--prod` as in production: no Studio, no details in errors |
| `lynk check` | Compiles everything and says what is wrong. `--format=json` or `github` for other programs |
| `lynk build` | Makes `dist/`, which runs with `java` alone |
| `lynk list` | Pages, endpoints and server functions, and who may use each. `--json` |
| `lynk compile FILE` | The Kotlin that a file becomes, with `--js` the JavaScript |
| `lynk make:page about` | A file to start from: also `make:component`, `make:endpoint`, `make:migration`, `make:job`, `make:middleware` |
| `lynk migrate` | Runs new migrations; `lynk migrate:rollback`, `lynk migrate:status` |
| `lynk queue:work` | Works the jobs in a process of its own |
| `lynk schedule:work` | Runs what is due, every minute; `lynk schedule:run` does it once |
| `lynk ui:add DataTable` | See [Ready-made components](ui-components.md) |
| `lynk clear` | Empties the cache folder |
| `lynk lsp` | See [Editors](editors.md) |

`.lynk` and `.lkot` are the same language, and one project may have both. A mistake is shown as `ui/pages/index.lynk:12:9`, with
what is wrong and often with what to write instead.

`bin/lynk` takes `JAVA_HOME`, `LYNK_JAVA_OPTS` (its own default is `-Xmx1024m`), `LYNK_KOTLIN` for an unpacked Kotlin
2.5.0, and `LYNK_CLASSPATH`: libraries for the app, with `:` between.

## lyn.json

| Key | What it is |
| --- | --- |
| `name` | The app's name |
| `navigation` | `spa` or `mpa`: see [Pages](pages.md#moving-between-pages) |
| `database` | The SQLite file |
| `login_path` | Where a page sends visitors who must sign in |
| `port` | 8080 |
| `host` | `127.0.0.1`. With `0.0.0.0` other computers can reach the app |
| `max_body_bytes` | The largest upload |
| `max_json_bytes` | The largest call of a server function |
| `queue_worker` | `false`: the web server doesn't work the jobs |
| `studio` | `false`: no Studio, also while developing |
| `hsts` | `true` behind a proxy with HTTPS: browsers use only HTTPS then |
| `trusted_proxies` | Addresses of proxies whose `X-Forwarded-For` counts |
| `redirect_hosts` | Other sites that `Page.redirect()` may go to |
| `pages`, `components`, `public`, `cache`, `bootstrap`, `migrations` | Folders and files, when they have other names |

## .env

Lines with `NAME=value`, for this computer only. `Env.get("NAME")` reads them, and what the system sets wins. Lyn itself
reads `APP_ENV` (`local` or `production`) and `APP_KEY`, the secret that signs sessions and links.

## On a server

```sh
lynk check my-app
lynk build my-app --out=dist
APP_ENV=production APP_KEY=... java -jar dist/app.jar --port=8080
```

`dist/` has the app, `lyn.json` and the public files. Neither the compiler nor your sources are in it, and it needs only a
Java 17 runtime. `java -jar dist/app.jar migrate` runs the migrations there, and `queue:work` and `schedule:run` work the
same way. With `LYNK_CLASSPATH` the libraries aren't in the jar: start it with
`java -cp dist/app.jar:my-library.jar dev.lyn.kotlin.cli.App`.

Put a proxy in front that does HTTPS, such as Caddy or nginx.
