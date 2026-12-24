package dev.lyn.kotlin.cli
import dev.lyn.kotlin.compiler.KotlinCompiler
import java.nio.file.Files
import java.nio.file.Path
fun main(args: Array<String>) {
    if (args[0] == "compile") {
        val p = Path.of(args[1])
        try {
            val cf = KotlinCompiler().compileOne(Files.readString(p), p.toString())
            if ("--js" in args) cf.jsComponents().forEach { (k, v) -> println("// $k ${cf.meta()[k]?.modules()}\n$v") } else println(cf.hostCode())
        } catch (e: dev.lyn.LynErrors.CompileError) { println(e.message); System.exit(1) }
    }
}
