@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.lyn.kotlin.compiler

import dev.lyn.LynConfig
import dev.lyn.LynErrors
import dev.lyn.LynErrors.CompileError
import dev.lyn.LynProject
import dev.lyn.compiler.Analyzer.Analysis
import dev.lyn.compiler.FileCompiler
import dev.lyn.compiler.FileCompiler.CompiledFile
import dev.lyn.compiler.HostCompiler
import dev.lyn.compiler.JsEmitter.CompMeta
import dev.lyn.compiler.SourceFile
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.Services
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** One build's files on their way through Kotlin's compiler, and what the plugin finds out there. */
class Job(val units: Map<String, Pair<Unit1, Generated>>, val index: Index? = null) { // by the path of the generated file
    val scripts = LinkedHashMap<String, LinkedHashMap<String, String>>() // file, component, code
    val debug = LinkedHashMap<String, LinkedHashMap<String, String>>() // the same with its source map
    val meta = LinkedHashMap<String, LinkedHashMap<String, CompMeta>>()
    val calls = LinkedHashMap<String, MutableSet<String>>()
    val errors = ArrayList<CompileError>()

    companion object {
        /** The running build: Kotlin's compiler makes the plugin itself, so it finds its work here. One build runs at a time. */
        @Volatile var current: Job? = null
        val lock = Any()
    }
}

class LynPlugin : CompilerPluginRegistrar() {
    override val pluginId: String get() = "dev.lyn.kotlin"
    override val supportsK2: Boolean get() = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val job = Job.current ?: return
        IrGenerationExtension.registerExtension(object : IrGenerationExtension {
            override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
                job.index?.read(job, moduleFragment)
                Browser(job, moduleFragment, pluginContext).run()
            }
        })
    }
}

/** .lynk and .lkot to classes and browser code: our own front end, Kotlin's compiler, and our plugin in it. */
class KotlinCompiler : HostCompiler {
    override fun analyze(source: String, file: String): Analysis = Front(source, file, "ui").run().analysis

    override fun compileOne(source: String, file: String): CompiledFile {
        val dir = Files.createTempDirectory("lynk-one")
        try {
            val p = Path.of(file).toAbsolutePath().normalize()
            return compile(null, mapOf(p to source), emptyList(), dir, HashMap()).values.first()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    override fun compile(config: LynConfig?, sources: Map<Path, String>, helpers: Collection<Path>, outDir: Path?, memory: MutableMap<String, ByteArray>): Map<Path, CompiledFile> =
        run(config, sources, helpers, outDir, memory, null)

    /** What is wrong with these sources, all of it; nothing is kept. The index gets the names and types that were found. */
    fun check(config: LynConfig?, sources: Map<Path, String>, helpers: Collection<Path>, index: Index? = null): List<CompileError> {
        val dir = Files.createTempDirectory("lynk-check")
        try {
            run(config, sources, helpers, dir, HashMap(), index)
            return emptyList()
        } catch (e: LynErrors.CompileErrors) {
            return e.errors
        } catch (e: CompileError) {
            return listOf(e)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun run(config: LynConfig?, sources: Map<Path, String>, helpers: Collection<Path>, outDir: Path?, memory: MutableMap<String, ByteArray>, index: Index?): Map<Path, CompiledFile> {
        val errors = ArrayList<CompileError>()
        val units = LinkedHashMap<Path, Unit1>()
        for ((path, text) in sources) {
            try {
                units[path] = Front(text, path.toString(), packageOf(path, config)).run()
            } catch (e: CompileError) {
                errors.add(e)
            }
        }
        if (errors.isNotEmpty()) throw many(errors)
        val components = LinkedHashMap<String, MutableList<String>>()
        for (u in units.values) for (f in u.functions) if (f.component) components.getOrPut(f.name) { ArrayList() }.add(u.pkg)
        for (u in units.values) for ((tag, pos) in u.tags) {
            if (tag in components || tag in u.imports) continue
            errors.add(CompileError(LynProject.unknownComponentMessage(tag, components.keys), u.source.file, u.source.line(pos), u.source.col(pos)))
        }
        val facades = HashMap<String, Unit1>()
        for (u in units.values) facades.put(u.facade, u)?.let { errors.add(CompileError("${u.source.file.substringAfterLast('/')} and ${it.source.file.substringAfterLast('/')} make the same class ${u.facade}: rename one, or give it another package", u.source.file, 1, 1)) }
        if (errors.isNotEmpty()) throw many(errors)

        val work = outDir ?: Files.createTempDirectory("lynk-build")
        try {
            val srcDir = work.resolve("generated")
            val files = LinkedHashMap<String, Pair<Unit1, Generated>>()
            val byPath = HashMap<Path, Pair<Unit1, Generated>>()
            for ((path, u) in units) {
                val g = u.link(components)
                val base = SourceFile.withoutExtension(path.fileName.toString())
                val f = srcDir.resolve(u.pkg.replace('.', '/')).resolve("$base.kt").toAbsolutePath().normalize()
                Files.createDirectories(f.parent)
                Files.writeString(f, g.code)
                files[f.toString()] = u to g
                byPath[path] = u to g
            }
            val classes = work.resolve("classes")
            Files.createDirectories(classes)
            val job = Job(files, index)
            host(job, files.keys + helpers.map { it.toString() }, classes)
            if (helpers.any { it.toString().endsWith(".java") }) java(helpers, classes)
            if (outDir == null) {
                Files.walk(classes).use { s -> s.filter { it.toString().endsWith(".class") }.forEach { memory[classes.relativize(it).toString().removeSuffix(".class").replace(File.separatorChar, '.')] = Files.readAllBytes(it) } }
            } else {
                // The loader reads the folder itself
                Files.walk(classes).use { s -> s.filter { Files.isRegularFile(it) }.forEach { val to = work.resolve(classes.relativize(it).toString()); Files.createDirectories(to.parent); Files.move(it, to) } }
                classes.toFile().deleteRecursively()
            }
            val out = LinkedHashMap<Path, CompiledFile>()
            for ((path, pair) in byPath.entries.sortedBy { it.key }) {
                val (u, g) = pair
                val key = u.source.file
                out[path] = CompiledFile(key, u.facade, FileCompiler.sha1Hex(u.source.text), g.code, job.scripts[key] ?: LinkedHashMap(), job.meta[key] ?: LinkedHashMap(), u.analysis, LinkedHashSet(job.calls[key] ?: emptySet())).debug(job.debug[key])
            }
            return out
        } finally {
            if (outDir == null) work.toFile().deleteRecursively()
        }
    }

    /** The package of a file that names none: its folder, seen from the project. */
    private fun packageOf(path: Path, config: LynConfig?): String {
        val root = config?.root?.toAbsolutePath()?.normalize()
        val dir = path.parent
        val parts = if (root != null && dir != null && dir.startsWith(root)) root.relativize(dir).map { it.toString() } else listOf("ui")
        return parts.map { p -> p.map { if (it.isLetterOrDigit() || it == '_') it else '_' }.joinToString("").let { if (it.isEmpty() || it[0].isDigit()) "_$it" else it } }.filter { it != "_" }.joinToString(".").ifEmpty { "ui" }
    }

    /** Kotlin's own compiler in this process. */
    private fun host(job: Job, files: Collection<String>, classes: Path) = synchronized(Job.lock) {
        val found = ArrayList<CompileError>()
        val collector = object : MessageCollector {
            private var errors = false
            override fun clear() {}
            override fun hasErrors() = errors
            override fun report(severity: CompilerMessageSeverity, message: String, location: CompilerMessageSourceLocation?) {
                if (severity == CompilerMessageSeverity.LOGGING || severity == CompilerMessageSeverity.OUTPUT) return
                if (!severity.isError) return
                errors = true
                found.add(place(job, message, location))
            }
        }
        val args = K2JVMCompilerArguments().apply {
            freeArgs = files.toList()
            destination = classes.toString()
            classpath = System.getProperty("java.class.path", "")
            noStdlib = true
            noReflect = true
            jvmTarget = "17"
            javaParameters = true
            moduleName = "app"
            suppressWarnings = true
            pluginClasspaths = arrayOf(home())
            languageVersion = "2.5"
        }
        Job.current = job
        val code = try { K2JVMCompiler().exec(collector, Services.EMPTY, args) } finally { Job.current = null }
        found.addAll(job.errors)
        // (beside other errors a missing `it` is mostly what they lead to: a list that isn't known has no items)
        if (found.any { Words.NO_IT !in (it.rawMessage ?: "") }) found.removeAll { Words.NO_IT in (it.rawMessage ?: "") }
        if (found.isNotEmpty()) throw many(found.distinctBy { "${it.file}:${it.line}:${it.col}:${it.rawMessage}" }.sortedWith(compareBy({ it.file }, { it.line }, { it.col })))
        if (code.code != 0) throw CompileError("Kotlin's compiler stopped (${code.name.lowercase().replace('_', ' ')}) without saying why", files.firstOrNull() ?: "", 1, 1)
    }

    /** Where our own classes are: the compiler loads the plugin from there. */
    private fun home(): String = File(KotlinCompiler::class.java.protectionDomain.codeSource.location.toURI()).path

    /** An error of Kotlin's compiler at the place in the source, in words that fit what was written there. */
    private fun place(job: Job, message: String, at: CompilerMessageSourceLocation?): CompileError {
        val pair = at?.let { job.units[File(it.path).path] ?: job.units[runCatching { File(it.path).canonicalPath }.getOrDefault("")] ?: job.units.entries.firstOrNull { e -> File(e.key).canonicalPath == File(it.path).canonicalPath }?.value }
        // The JVM's own limit; the message names a class and a function, and no place
        Regex("Method too large: ([\\w/]+)Kt\\.(\\w+)").find(message)?.let { m ->
            val name = m.groupValues[2].substringBefore('$')
            for ((u, _) in job.units.values) u.functions.firstOrNull { it.name == name }?.let {
                return CompileError("$name is too large: Java takes at most 64 KB of code in one function. Move parts of it into components of their own", u.source.file, u.source.line(it.bodyPos), 1)
            }
        }
        if (pair == null) return CompileError(message, at?.path ?: "", maxOf(1, at?.line ?: 1), maxOf(1, at?.column ?: 1))
        val (u, g) = pair
        val lines = Source(g.code, "")
        val pos = lines.offset(at.line, at.column)
        val src = g.source(pos)
        return CompileError(Words.of(message, u, src, lines.lineText(at.line).substring((at.column - 1).coerceIn(0, lines.lineText(at.line).length))), u.source.file, u.source.line(src), u.source.col(src))
    }

    /** The app's Java files, with the Kotlin classes there already. */
    private fun java(helpers: Collection<Path>, classes: Path) {
        val javac = javax.tools.ToolProvider.getSystemJavaCompiler() ?: throw CompileError("app/ has Java files, and this Java can't compile them: run it with a JDK", helpers.first { it.toString().endsWith(".java") }.toString(), 1, 1)
        val diags = javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>()
        javac.getStandardFileManager(diags, null, Charsets.UTF_8).use { fm ->
            val ok = javac.getTask(null, fm, diags, listOf("-g", "-parameters", "-proc:none", "-d", classes.toString(), "-classpath", classes.toString() + File.pathSeparator + System.getProperty("java.class.path", "")), null,
                fm.getJavaFileObjectsFromFiles(helpers.filter { it.toString().endsWith(".java") }.map { it.toFile() })).call()
            if (!ok) throw many(diags.diagnostics.filter { it.kind == javax.tools.Diagnostic.Kind.ERROR }.map { CompileError(it.getMessage(null), it.source?.name ?: "", maxOf(1, it.lineNumber.toInt()), maxOf(1, it.columnNumber.toInt())) })
        }
    }

    companion object {
        fun many(errors: List<CompileError>): CompileError = if (errors.size == 1) errors[0] else LynErrors.CompileErrors(errors)
    }
}

/** Kotlin's messages where they would speak of code that nobody wrote. */
object Words {
    const val NO_IT = "There is no `it` here. The event of a handler gets a name: onInput={{ e -> text = e.target.value }}"
    fun of(message: String, u: Unit1, pos: Int, code: String): String {
        val word = Regex("[A-Za-z_][A-Za-z0-9_]*").find(u.source.text, pos)?.takeIf { it.range.first == pos }?.value
        val inComponent = u.functions.lastOrNull { it.component && it.bodyPos in 0..pos && pos < it.bodyPos + it.body.length }
        if (("'val' cannot be reassigned" in message || "Val cannot be reassigned" in message) && inComponent != null) {
            val name = Regex("[A-Za-z_][A-Za-z0-9_]*").find(code)?.value
            if (name != null && name in inComponent.states) return "State changes in handlers only, not while the page is drawn: `$name` can be set in onClick={{ ... }}, or in a `fun` of the component that a handler calls"
        }
        // (`it.target`: the compiler's own libraries have a package `it`, so the name behind the dot is what isn't found)
        if ("Unresolved reference 'it'" in message || "Unresolved reference" in message && "receiver" !in message && Regex("\\bit\\s*\\??\\.\\s*$").containsMatchIn(u.source.text.substring(maxOf(0, pos - 8), pos))) return NO_IT
        if ("no value passed for parameter" in message.lowercase() && u.source.text.getOrNull(pos - 1) == '<') return message.replace("parameter", "the parameter") + " <$word>"
        return message
    }
}
