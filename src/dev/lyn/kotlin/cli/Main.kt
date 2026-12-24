package dev.lyn.kotlin.cli

import dev.lyn.cli.LynCli
import dev.lyn.compiler.FileCompiler
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val code = run(args.toList())
    if (code != 0) exitProcess(code)
}

fun run(args: List<String>): Int {
    val rest = args.drop(1)
    return when (args.firstOrNull()) {
        "compile" -> compile(rest)
        else -> LynCli.run(args.toTypedArray(), System.out, System.err)
    }
}

/** What a file becomes: the Kotlin that Kotlin's compiler gets, or with --js the browser's part. */
private fun compile(args: List<String>): Int {
    val file = args.firstOrNull { !it.startsWith("-") }
    if (file == null) { System.err.println("Usage: lynk compile <file.lynk> [--js]"); return 1 }
    try {
        val out = FileCompiler.compileSource(java.nio.file.Files.readString(Path.of(file)), file, null)
        if ("--js" in args) for ((name, code) in out.jsComponents()) println("// $name ${out.meta()[name]?.modules()}\n$code")
        else println(out.hostCode())
        return 0
    } catch (e: RuntimeException) {
        System.err.println(e.message)
        return 1
    }
}
