package dev.lyn.kotlin.cli

import dev.lyn.LynConfig
import dev.lyn.LynErrors
import dev.lyn.LynProject
import dev.lyn.cli.LynCli
import dev.lyn.compiler.Analyzer.AuthAnn
import dev.lyn.compiler.Analyzer.PermissionAnn
import dev.lyn.compiler.FileCompiler
import dev.lyn.json.LynJson
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val code = try { run(args.toList()) } catch (e: Exception) { System.err.println(words(e)); 1 }
    if (code != 0) exitProcess(code)
}

/** What a command understands. Anything else is an error, not something to pass over. */
object Options {
    private class Has(val values: Set<String> = emptySet(), val flags: Set<String> = emptySet(), val names: Int = 1)

    private val serve = Has(setOf("--port", "--host", "--split", "--split-port"), setOf("--prod", "--service", "--no-worker"))
    private val all = mapOf(
        "new" to Has(setOf("--preset", "--ext"), setOf("--minimal", "--api", "--saas")),
        "serve" to serve, "dev" to serve,
        "check" to Has(setOf("--format")), "build" to Has(setOf("--out")),
        "list" to Has(flags = setOf("--json")), "routes" to Has(flags = setOf("--json")),
        "compile" to Has(flags = setOf("--js")), "clear" to Has(),
        "migrate" to Has(setOf("--connection")), "migrate:status" to Has(setOf("--connection")), "migrate:rollback" to Has(setOf("--connection", "--step")),
        "queue:work" to Has(setOf("--dir"), setOf("--once")), "schedule:run" to Has(setOf("--studio")), "schedule:work" to Has(),
        "split:plan" to Has(flags = setOf("--json")),
        "ui:list" to Has(), "ui:add" to Has(setOf("--branch"), setOf("--all", "--force"), 2), "ui:crud" to Has(setOf("--fields"), setOf("--virtual", "--auth", "--force"), 2),
        "ui:export" to Has(setOf("--out", "--name", "--version", "--author", "--description", "--license", "--tags")), "ui:install" to Has(flags = setOf("--force"), names = 2),
        "lsp" to Has(names = 0),
    ) + Make.kinds.associate { "make:$it" to Has(names = 2) }

    fun has(command: String) = command in all

    fun check(command: String, args: List<String>, names: Int = all.getValue(command).names) {
        val has = all.getValue(command)
        var i = 0
        var given = 0
        while (i < args.size) {
            val a = args[i++]
            if (!a.startsWith("-")) { if (++given > names) throw Stop("lynk $command: what is $a for?"); continue }
            val name = a.substringBefore('=')
            when {
                name in has.flags -> if ('=' in a) throw Stop("$name takes no value")
                name !in has.values -> throw Stop("lynk $command has no option $name" + (has.values + has.flags).let { if (it.isEmpty()) "" else ". It has ${it.joinToString()}" })
                '=' !in a && name != "--split" -> if (i >= args.size) throw Stop("$name needs a value") else i++
                '=' !in a && i < args.size && !args[i].startsWith("-") && ('=' in args[i] || !Files.isDirectory(Path.of(args[i]))) -> i++
            }
        }
    }

    /** The server part reads --out=file only: "--out file" becomes that. */
    fun joined(command: String, args: List<String>): List<String> {
        val values = all[command]?.values ?: return args
        val out = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i++]
            out.add(if (a in values && a != "--split" && i < args.size) "$a=${args[i++]}" else a)
        }
        return out
    }

    fun value(args: List<String>, name: String): String? {
        args.firstOrNull { it.startsWith("$name=") }?.let { return it.substring(name.length + 1) }
        return args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    }

    /** The arguments that are no options. */
    fun names(command: String, args: List<String>): List<String> {
        val values = all.getValue(command).values
        return args.filterIndexed { i, a -> !a.startsWith("-") && args.getOrNull(i - 1)?.let { it in values } != true }
    }
}

fun run(args: List<String>): Int {
    val command = args.firstOrNull() ?: "help"
    val rest = args.drop(1)
    when (command) {
        "help", "--help", "-h" -> { println(help()); return 0 }
        "version", "--version", "-v" -> { println("lyn-kotlin ${LynConfig.VERSION} (Kotlin ${KotlinVersion.CURRENT}, Java ${System.getProperty("java.version")})"); return 0 }
    }
    if (!Options.has(command)) throw Stop(if (command.startsWith("make:")) "There is no $command. There is ${Make.kinds.joinToString { "make:$it" }}" else "lynk has no command $command: see lynk help")
    if ("--help" in rest || "-h" in rest) { println(help()); return 0 }
    Options.check(command, rest)
    val names = Options.names(command, rest)
    if (command == "new") {
        val name = names.firstOrNull() ?: throw Stop("lynk new needs a name: lynk new my-app")
        val presets = listOf("minimal", "api", "saas").filter { "--$it" in rest }
        if (presets.size > 1) throw Stop("One starter at a time: ${presets.joinToString(" or ") { "--$it" }}")
        val preset = presets.firstOrNull() ?: Options.value(rest, "--preset") ?: "default"
        val dir = Starters.make(name, preset, (Options.value(rest, "--ext") ?: "lynk").removePrefix("."))
        println("Made a new app ($preset) in $dir. Next: lynk dev $name")
        return 0
    }
    if (command.startsWith("make:")) {
        val name = names.firstOrNull() ?: throw Stop("lynk $command needs a name")
        val (file, hint) = Make.make(command.substring(5), name, folder(names.getOrNull(1)))
        println("Made $file")
        if (hint != null) println(hint)
        return 0
    }
    if (command == "compile") return compile(names.firstOrNull() ?: throw Stop("lynk compile needs a file: lynk compile ui/pages/index.lynk"), "--js" in rest)
    if (command != "ui:add" && command != "ui:crud" && command != "ui:export" && command != "ui:install" && command != "lsp") folder(names.firstOrNull())
    when (command) {
        "lsp" -> {
            // Only the protocol goes to the editor: what anything else prints is for its log
            val out = System.out
            System.setOut(System.err)
            return Lsp(System.`in`.buffered(), out).run()
        }
        "clear" -> {
            // "cache" in lyn.json may be any folder: what clear empties holds nothing else of the app
            val app = LynConfig.load(folder(names.firstOrNull()))
            val root = app.root.toAbsolutePath().normalize()
            val cache = app.cacheDir.toAbsolutePath().normalize()
            val kept = listOf("lyn.json", "app", "database", "storage", "ui", "public", ".git").map(root::resolve) + listOf(app.uiDir, app.publicDir).map { it.toAbsolutePath().normalize() }
            if (!cache.startsWith(root) || kept.any { it.startsWith(cache) || cache.startsWith(it) }) throw Stop("The cache folder of lyn.json, $cache, isn't only a cache: nothing was deleted")
        }
        "list", "routes" -> { list(folder(names.firstOrNull()), "--json" in rest); return 0 }
        "build" -> {
            val dir = folder(names.firstOrNull())
            val out = Options.value(rest, "--out")?.let { Path.of(it) } ?: dir.resolve("dist")
            Build.build(dir, out)
            println("Built $out. Start it with: java -jar ${out.resolve("app.jar")} --port 8080 (it needs an APP_KEY)")
            return 0
        }
    }
    return LynCli.run((listOf(command) + Options.joined(command, rest)).toTypedArray(), System.out, System.err)
}

private fun folder(name: String?): Path {
    val dir = Path.of(name ?: ".")
    if (!Files.isDirectory(dir)) throw Stop("There is no folder $name")
    return dir.toAbsolutePath().normalize()
}

private fun words(e: Throwable): String = when (e) {
    is java.nio.file.AccessDeniedException -> "No permission: ${e.message}"
    is java.nio.file.NoSuchFileException -> "There is no ${e.message}"
    is LynErrors.CompileErrors -> e.errors.joinToString("\n") { it.message ?: "" }
    else -> e.message ?: e.toString()
}

/** What a file becomes: the Kotlin that Kotlin's compiler gets, or with --js the browser's part. */
private fun compile(file: String, js: Boolean): Int {
    // A file of an app is compiled with the app, whose other files it may use
    val path = Path.of(file).toAbsolutePath().normalize()
    if (!Files.isRegularFile(path)) throw Stop("There is no file $file")
    val root = generateSequence(path.parent) { it.parent }.firstOrNull { Files.exists(it.resolve("lyn.json")) }
    val out = root?.let { val p = LynProject(LynConfig.load(it)); try { p.rebuild(); p.compiledFiles()[path] } finally { p.close() } }
        ?: FileCompiler.compileSource(Files.readString(path), file, null)
    if (!js) println(out.hostCode())
    else if (out.jsComponents().values.all { it.isEmpty() }) println("// No JavaScript: nothing in this file has state or handlers")
    else for ((name, code) in out.jsComponents()) if (code.isNotEmpty()) println("// $name (needs ${out.meta()[name]?.modules()?.joinToString()})\n$code")
    return 0
}

/** Pages, endpoints and server functions, with who may use them. */
private fun list(dir: Path, json: Boolean) {
    val p = LynProject.fromDir(dir)
    val rows = ArrayList<Map<String, Any?>>()
    fun row(kind: String, name: String, method: String, address: String, access: String, file: String) {
        rows.add(linkedMapOf("kind" to kind, "name" to name, "method" to method, "address" to address, "access" to access, "file" to p.displayPath(Path.of(file))))
    }
    val pages = p.pageRoutes()
    for (r in pages) {
        // A layout's guard is one of the page's too
        val parts = (r.layouts() + r.comp()).mapNotNull { p.components()[it] }
        val who = parts.map { access(it.auth(), it.permissions(), it.middleware(), null) }.filter { it != "everybody" }.distinct()
        row("page", r.comp(), "GET", r.pattern(), who.joinToString().ifEmpty { "everybody" }, r.file())
    }
    for (e in p.endpoints()) row("endpoint", e.name(), e.methods().joinToString(","), e.pattern(), access(e.auth(), e.permissions(), e.middleware(), null), e.file())
    val called = p.serverRegistry().browserCalled()
    for (f in called) row("function", f.name(), "POST", "", access(f.auth(), f.permissions(), f.middleware(), null), f.file())
    for (f in p.adminOnlyFunctions()) row("function", f.name(), "", "", access(f.auth(), f.permissions(), f.middleware(), "Lyn Admin"), f.file())
    for (f in p.serverRegistry().all()) if (f !in called) row("server", f.name(), "", "", if (f.service() != null) "service ${f.service()}" else "the server's own code", f.file())
    for (c in p.components().values) if (pages.none { it.comp() == c.name() }) row("component", c.name(), "", "", access(c.auth(), c.permissions(), c.middleware(), null).replace("everybody", ""), c.file())
    if (json) { println(LynJson.stringify(rows)); return }
    val columns = listOf("kind", "name", "method", "address", "access", "file")
    val width = columns.associateWith { c -> rows.maxOfOrNull { (it[c] as String).length } ?: 0 }
    for (r in rows) println(columns.joinToString("  ") { (r[it] as String).padEnd(width.getValue(it)) }.trimEnd())
}

private fun access(auth: AuthAnn?, permissions: List<PermissionAnn>?, middleware: List<String>?, where: String?): String {
    val out = ArrayList<String>()
    if (where != null) out.add(where)
    if (auth != null) out.add(if (auth.ability().isNullOrEmpty()) "signed in" else "ability ${auth.ability()}")
    for (x in permissions.orEmpty()) out.add("permission ${x.key()}")
    for (m in middleware.orEmpty()) out.add("middleware $m")
    return out.joinToString().ifEmpty { "everybody" }
}

private fun help() = """
Lyn Kotlin ${LynConfig.VERSION}, incubating: early, not security-reviewed, may change

Usage: lynk <command> [options]

  new <dir> [--minimal|--api|--saas]  Make a new app (--ext=lkot: its files end in .lkot)
  dev [dir] [--port=8080]             Serve the app with Studio; a change is on the page a moment later
  serve [dir] [--port=8080] [--prod]  The same; --prod: as in production (--host=127.0.0.1 --no-worker
                                      --service --split=name=url,...)
  check [dir] [--format=json|github]  Compile everything and tell what is wrong
  build [dir] [--out=dist]            Make a folder that runs with java alone: java -jar dist/app.jar
  list [dir] [--json]                 Pages, endpoints and server functions, and who may use them
  compile <file.lynk> [--js]          Print the Kotlin, or the JavaScript, that a file becomes
  make:page about [dir]               Write a file that compiles as it is; also make:component,
                                      make:endpoint, make:migration, make:job, make:middleware
  migrate [dir]                       Run the migrations that haven't run
  migrate:rollback [dir] [--step=1]   Take the last ones back
  migrate:status [dir]                List them
  queue:work [dir] [--once]           Do the jobs in the queue
  schedule:run [dir]                  Run the tasks that are due (call it each minute)
  schedule:work [dir]                 Run them each minute, until it is stopped
  split:plan [dir]                    Which functions --split moves to a process of their own
  ui:list, ui:add <Name> [dir]        The ready-made components; copy one into the app (--all --force)
  ui:crud <Name> [dir]                A page that lists, edits and deletes a table's rows
                                      (--fields=title:string,price:float --auth --virtual --force)
  ui:export <file>, ui:install <file> A component as one .lyn-ui.json file, and back
  clear [dir]                         Empty the cache folder
  lsp                                 The language server, over stdin and stdout
  version, help""".trim('\n')
