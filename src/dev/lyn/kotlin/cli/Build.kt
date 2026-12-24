@file:JvmName("App")

package dev.lyn.kotlin.cli

import dev.lyn.LynConfig
import dev.lyn.LynProject
import dev.lyn.auth.LynAuth
import dev.lyn.cli.LynCli
import java.io.File
import java.io.ObjectInputFilter
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.system.exitProcess

/** `lynk build`: a folder with one jar that runs with `java` alone: no Kotlin compiler, no sources. */
object Build {
    private const val INDEX = "META-INF/lynk/app"

    fun build(dir: Path, out: Path) {
        val project = LynProject(LynConfig.load(dir))
        val config = project.config()
        val target = out.toAbsolutePath().normalize()
        if (config.root.startsWith(target) || config.sourceDirs().any { target.startsWith(it) } || target.startsWith(config.publicDir)) throw Stop("lynk build can't write to $out: the app itself is there")
        if (Files.exists(target) && (!Files.isDirectory(target) || (!Files.exists(target.resolve("app.jar")) && Files.list(target).use { it.findFirst().isPresent }))) throw Stop("$out has something else in it: lynk build needs a folder of its own")
        project.rebuild()
        val built = project.toBuilt()
        Files.createDirectories(target)
        val part = target.resolve("app.jar.part")
        val names = HashSet<String>()
        val manifest = Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"; mainAttributes[Attributes.Name.MAIN_CLASS] = "dev.lyn.kotlin.cli.App" }
        JarOutputStream(Files.newOutputStream(part)).use { jar ->
            fun add(name: String, bytes: ByteArray) {
                if (!names.add(name)) return
                jar.putNextEntry(JarEntry(name).also { it.time = 315619200000 }) // the same app is the same jar
                jar.write(bytes)
                jar.closeEntry()
            }
            add("META-INF/MANIFEST.MF", java.io.ByteArrayOutputStream().also { manifest.write(it) }.toByteArray())
            add(INDEX, java.io.ByteArrayOutputStream().also { b -> ObjectOutputStream(b).use { it.writeObject(built) } }.toByteArray())
            val classes = project.classesDir()
            Files.walk(classes).use { s -> s.filter { Files.isRegularFile(it) && !it.startsWith(classes.resolve("generated")) }.sorted().toList() }
                .forEach { add(classes.relativize(it).toString().replace(File.separatorChar, '/'), Files.readAllBytes(it)) }
            for (from in listOf(jarOf(LynProject::class.java), jarOf(Unit::class.java))) JarFile(from).use { source ->
                for (e in source.entries()) if (!e.isDirectory && wanted(e.name)) add(e.name, source.getInputStream(e).use { it.readAllBytes() })
            }
        }
        project.close()
        Files.move(part, target.resolve("app.jar"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val json = config.root.resolve("lyn.json")
        if (Files.isRegularFile(json)) Files.copy(json, target.resolve("lyn.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val public = config.root.relativize(config.publicDir.toAbsolutePath().normalize())
        target.resolve(public).toFile().takeIf { it.exists() && !public.startsWith("..") }?.deleteRecursively()
        if (Files.isDirectory(config.publicDir)) Files.walk(config.publicDir).use { it.toList() }.forEach { f ->
            val rel = config.publicDir.relativize(f)
            if (rel.any { it.toString().startsWith(".") && it.toString() != ".well-known" }) return@forEach
            val to = target.resolve(public).resolve(rel.toString())
            if (Files.isDirectory(f)) Files.createDirectories(to) else Files.copy(f, to)
        }
    }

    private fun wanted(name: String) = !name.startsWith("dev/lyn/kotlin/compiler/") && !name.startsWith("starters/") && !name.startsWith("dev/lyn/ui/components/") && name != "dev/lyn/ui/crud.lynk" && name != "META-INF/MANIFEST.MF" && !name.endsWith(".kotlin_module") &&
        !name.startsWith("META-INF/services/dev.lyn.compiler.") && !name.startsWith("META-INF/services/org.jetbrains.kotlin.") && !name.startsWith("META-INF/versions/") && !name.startsWith("META-INF/maven/")

    private fun jarOf(c: Class<*>): File = File(c.protectionDomain.codeSource.location.toURI())

    /** What `lynk build` put into this program. Only our own classes and Java's collections are read. */
    fun load(): LynProject.Built {
        val file = Build::class.java.getResourceAsStream("/$INDEX") ?: throw Stop("This jar has no app in it: lynk build makes one")
        return ObjectInputStream(file.buffered()).use {
            it.objectInputFilter = ObjectInputFilter.Config.createFilter("dev.lyn.**;java.util.*;java.lang.*;kotlin.collections.*;!*")
            it.readObject() as LynProject.Built
        }
    }
}

/** The built app: `java -jar app.jar [serve|migrate|...] [--port 8080]`. Its files are where the jar is. */
fun main(args: Array<String>) {
    val commands = setOf("serve", "migrate", "migrate:status", "migrate:rollback", "queue:work", "schedule:run", "schedule:work")
    val command = args.firstOrNull()?.takeIf { !it.startsWith("-") }
    val code = try {
        if (command != null && command !in commands) throw Stop("Not a command: $command. There is ${commands.joinToString()}")
        LynProject.useBuilt(Build.load())
        LynConfig.markProduction()
        val root = System.getenv("LYN_APP_DIR")?.takeIf { it.isNotBlank() } ?: File(LynProject::class.java.protectionDomain.codeSource.location.toURI()).parent
        LynConfig.load(Path.of(root)) // reads .env, when there is one beside the jar
        LynAuth.secret()
        val rest = if (command == null) args.toList() else args.drop(1)
        Options.check(command ?: "serve", rest, 0)
        LynCli.run((listOf(command ?: "serve", root) + rest).toTypedArray(), System.out, System.err)
    } catch (e: Exception) {
        System.err.println(e.message ?: e.toString())
        1
    }
    if (code != 0) exitProcess(code)
}
