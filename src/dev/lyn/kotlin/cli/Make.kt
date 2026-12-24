package dev.lyn.kotlin.cli

import dev.lyn.LynConfig
import dev.lyn.compiler.SourceFile
import dev.lyn.json.LynJson
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** What went wrong in a command, in words for the person at the keyboard. */
class Stop(message: String) : RuntimeException(message)

/** `lynk new`: the starters are real files, in resources/starters. */
object Starters {
    private val files = mapOf(
        "minimal" to listOf("app/AppSetup.kt", "ui/pages/layout.lynk", "ui/pages/index.lynk"),
        "api" to listOf("app/AppSetup.kt", "ui/api/items.lynk"),
        "default" to listOf("app/AppSetup.kt", "ui/pages/layout.lynk", "ui/pages/index.lynk", "ui/pages/login.lynk", "ui/pages/dashboard.lynk", "ui/pages/not_found.lynk", "ui/components/Greeting.lynk", "public/style.css"),
        "saas" to listOf("ui/pages/projects.lynk", "ui/pages/settings.lynk"),
    )

    fun make(folder: String, preset: String, ext: String): Path {
        if (preset !in files) throw Stop("There is no starter \"$preset\": default, minimal, api or saas")
        if (ext !in SourceFile.EXTENSIONS) throw Stop("--ext is lynk or lkot, not $ext")
        val dir = Path.of(folder).toAbsolutePath().normalize()
        if (Files.exists(dir, NOFOLLOW_LINKS) && (!Files.isDirectory(dir) || Files.list(dir).use { s -> s.anyMatch { it.fileName.toString() !in setOf(".git", ".DS_Store") } })) throw Stop("$folder isn't empty: a new app needs a folder of its own")
        val name = title(dir.fileName?.toString() ?: "")
        fun text(starter: String, file: String): String {
            val raw = Starters::class.java.getResourceAsStream("/starters/$starter/$file")!!.use { String(it.readAllBytes()) }
            val saas = preset == "saas"
            return raw.replace("%EXT%", ext).replace("%TITLE%", quote(name))
                .replace("%TABLES%\n", if (saas) "    Db.run(\"\"\"CREATE TABLE IF NOT EXISTS projects (\n        id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL REFERENCES users(id), name TEXT NOT NULL,\n        plan TEXT NOT NULL DEFAULT 'free', created_at TEXT NOT NULL DEFAULT (datetime('now')))\"\"\")\n\n" else "\n")
                .replace("%LINKS%", if (saas) "            <p><a href=\"/projects\">Projects</a> <a href=\"/settings\">Settings</a></p>\n" else "")
        }
        val out = LinkedHashMap<String, String>()
        out["lyn.json"] = """{
  "name": ${LynJson.quote(name)},
  "sources": ["ui"],
  "pages": ${if (preset == "api") "false" else "\"ui/pages\""},
  "components": "ui/components",
  "extension": "$ext",
  "public": "public",
  "cache": ".lyn-cache",
  "navigation": "spa",
${if (preset == "default" || preset == "saas") "  \"login_path\": \"/login\",\n" else ""}  "bootstrap": "app/AppSetup.kt",
  "database": "database/app.sqlite",
  "migrations": "database/migrations",
  "port": 8080
}
"""
        out[".gitignore"] = ".env\n/.lyn-cache/\n/.lyn-queue/\n/storage/\n/database/*.sqlite*\n/dist/\n"
        for (starter in if (preset == "saas") listOf("default", "saas") else listOf(preset)) for (f in files.getValue(starter)) out[f.replace(Regex("\\.lynk$"), ".$ext")] = text(starter, f)
        for (d in listOf("public", "database/migrations") + if (preset == "api") emptyList() else listOf("ui/components")) if (out.keys.none { it.startsWith("$d/") }) out["$d/.gitkeep"] = ""
        for ((f, t) in out) { val p = dir.resolve(f); Files.createDirectories(p.parent); Files.writeString(p, t, CREATE_NEW, WRITE) }
        secret(dir.resolve(".env"), "APP_NAME=${LynJson.quote(name)}\nAPP_ENV=local\n# Signs sessions. Every place where the app runs has its own\nAPP_KEY=${key()}\n")
        return dir
    }

    /** A Kotlin string with this text. */
    private fun quote(s: String) = LynJson.quote(s).replace("$", "\\$").replace("<", "\\u003c")

    /** Readable by its owner only, from its first byte on. */
    private fun secret(file: Path, text: String) {
        val posix = "posix" in file.fileSystem.supportedFileAttributeViews()
        if (posix) Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else Files.createFile(file)
        Files.writeString(file, text)
    }

    private fun key() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** "my-shop" is "My Shop". */
    private fun title(folder: String) = folder.split('-', '_', '.', ' ').filter { it.isNotEmpty() }.joinToString(" ") { it.replaceFirstChar(Char::uppercase) }.ifEmpty { "Lyn App" }
}

/** `lynk make:...`: one file that compiles as it is; a file that is there already stays. */
object Make {
    val kinds = listOf("page", "component", "endpoint", "migration", "job", "middleware")

    /** The file, and what to do next. */
    fun make(kind: String, name: String, dir: Path): Pair<Path, String?> {
        if (!Files.isRegularFile(dir.resolve("lyn.json"))) throw Stop("There is no lyn.json in $dir: lynk make:$kind NAME [dir]")
        val cfg = LynConfig.load(dir)
        val app = cfg.root.resolve("app")
        var hint: String? = null
        val file: Path
        val text: String
        when (kind) {
            "page" -> {
                val route = name.trim('/')
                if (!Regex("[a-z0-9_\\-\\[\\]/.]+").matches(route) || route.split('/').any { it.isEmpty() || it == "." || it == ".." }) throw Stop("lynk make:page takes a path such as about, users/[id] or blog/[...slug]")
                val pages = cfg.pagesDir() ?: throw Stop("lyn.json says \"pages\": false: pages are the ones with @Page here")
                val params = Regex("\\[(?:\\.\\.\\.)?([a-zA-Z_][a-zA-Z0-9_]*)]").findAll(route).map { it.groupValues[1] }.toList()
                val comp = pascal(route) + if (pascal(route) == "Page") "View" else ""
                file = SourceFile.target(pages, route, cfg.extension)
                text = "fun $comp(${params.joinToString { "$it: String" }}): LynNode {\n    Page.title(\"$comp\")\n\n    return (\n        <section>\n            <h1>$comp</h1>\n" +
                    params.joinToString("") { "            <p>$it: {$it}</p>\n" } + "        </section>\n    )\n}\n"
            }
            "component" -> {
                className(kind, name, "UserCard")
                file = SourceFile.target(cfg.componentsDir(), name, cfg.extension)
                text = "fun $name(title: String, children: LynNode? = null): LynNode {\n    return (\n        <section class=\"${kebab(name)}\">\n            <h2>{title}</h2>\n            {children}\n        </section>\n    )\n}\n"
            }
            "endpoint" -> {
                if (!Regex("[a-z][a-z0-9_-]*").matches(name)) throw Stop("lynk make:endpoint takes a name such as reports")
                val fn = pascal(name)
                file = SourceFile.target(cfg.uiDir.resolve("api"), name, cfg.extension)
                text = """import dev.lyn.http.LynRequest

@Route("/api/$name")
@Auth
fun list$fn(): Map<String, Any?> = mapOf("items" to listOf<String>())

@Route("/api/$name", methods = ["POST"])
@Auth
fun create$fn(req: LynRequest): Map<String, Any?> {
    val data = validate(req.jsonMap(), mapOf("name" to "required|string|max:120"))
    return mapOf("ok" to true, "name" to data["name"])
}
"""
                hint = "Both are for people who are signed in; @Public instead of @Auth opens one to everybody"
            }
            "job" -> {
                className(kind, name, "SendReport")
                val job = kebab(name).replace('-', '.')
                file = app.resolve("$name.kt")
                text = """package app

import dev.lyn.queue.LynQueue

/** The queue's job "$job": $name.later(mapOf("id" to 1)) has it done by the queue worker. */
object $name {
    fun register() {
        LynQueue.define("$job", 3) { payload, job -> run(payload, job) }
    }

    fun later(payload: Map<String, Any?>): String = LynQueue.dispatch("$job", payload)

    private fun run(payload: Map<String, Any?>, job: LynQueue.JobContext): Any? {
        job.progress(100, "done")
        return null
    }
}
"""
                hint = "Add $name.register() to configure() in app/AppSetup.kt"
            }
            "middleware" -> {
                className(kind, name, "Audit")
                file = app.resolve("$name.kt")
                text = """package app

import dev.lyn.http.LynApp
import dev.lyn.http.LynRequest
import dev.lyn.http.LynResponse
import java.util.function.Function

/** Runs around a request: what it returns is the answer. */
class $name : LynApp.Middleware {
    override fun apply(req: LynRequest, next: Function<LynRequest, LynResponse>): LynResponse {
        return next.apply(req)
    }
}
"""
                hint = "In configure() of app/AppSetup.kt: app.use($name()) for every request, or app.middleware(\"${kebab(name)}\", $name()) for what says @Middleware(\"${kebab(name)}\")"
            }
            "migration" -> {
                if (!Regex("[a-z][a-z0-9_]*").matches(name)) throw Stop("lynk make:migration takes a name such as create_notes or add_done_to_notes")
                val cls = "M" + ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + "_" + name
                if (Files.isDirectory(cfg.migrationsDir) && Files.list(cfg.migrationsDir).use { s -> s.anyMatch { it.fileName.toString().endsWith("_$name.kt") } }) throw Stop("There is a migration called $name already")
                file = cfg.migrationsDir.resolve("$cls.kt")
                val add = Regex("add_([a-z0-9_]+)_to_([a-z0-9_]+)").matchEntire(name)
                val (up, down) = if (add != null) {
                    val (column, table) = add.destructured
                    "db.changeTable(\"$table\") { string(\"$column\").nullable() }" to "db.changeTable(\"$table\") { dropColumn(\"$column\") }"
                } else {
                    val table = Regex("create_([a-z0-9_]+?)(?:_table)?").matchEntire(name)?.groupValues?.get(1) ?: name
                    "db.createTable(\"$table\") {\n            id()\n            string(\"title\")\n            timestamps()\n        }" to "db.dropTable(\"$table\")"
                }
                val pkg = cfg.root.relativize(cfg.migrationsDir.toAbsolutePath().normalize()).joinToString(".") { it.toString().replace(Regex("\\W"), "_") }
                text = "package $pkg\n\nimport dev.lyn.kotlin.*\n\nclass $cls : Migration {\n    override fun up(db: Connection) {\n        $up\n    }\n\n    override fun down(db: Connection) {\n        $down\n    }\n}\n"
                hint = "Run it with: lynk migrate"
            }
            else -> throw Stop("There is no make:$kind. There is ${kinds.joinToString { "make:$it" }}")
        }
        if (Files.exists(file, NOFOLLOW_LINKS)) throw Stop("$file is there already: nothing written")
        Files.createDirectories(file.parent)
        Files.writeString(file, text, CREATE_NEW, WRITE)
        return file to hint
    }

    private fun className(kind: String, name: String, like: String) { if (!Regex("[A-Z][A-Za-z0-9]*").matches(name)) throw Stop("lynk make:$kind takes a name such as $like") }
    private fun pascal(s: String) = s.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }.joinToString("") { it.replaceFirstChar(Char::uppercase) }.ifEmpty { "Home" }.let { if (it[0].isDigit()) "P$it" else it }
    private fun kebab(s: String) = s.replace(Regex("([a-z0-9])([A-Z])"), "$1-$2").lowercase()
}
