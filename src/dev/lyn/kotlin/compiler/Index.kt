@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.lyn.kotlin.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName

/** Something with a name in a source file: where it stands, what it is, and where it is declared. */
class Known(val from: Int, val to: Int, val name: String, val text: String, val type: String, val file: String?, val at: Int, val declared: Boolean)

/** A property or function that a value of some type has. */
class Member(val name: String, val text: String, val type: String, val function: Boolean)

/** What an editor asks for, taken from the tree of Kotlin's compiler: names with their types, by file, and what each type has. */
class Index {
    val files = LinkedHashMap<String, MutableList<Known>>()
    val members = HashMap<String, List<Member>>()
    /** The app's own functions and values, by name: what completion offers in every file, and its import. */
    val top = LinkedHashMap<String, Pair<String, String>>()

    private val texts = HashMap<String, String>()

    fun read(job: Job, module: IrModuleFragment) {
        for (f in module.files) {
            val home = job.units[f.fileEntry.name]
            val file = home?.first?.source?.file ?: f.fileEntry.name
            for (d in f.declarations) if (!(d is IrDeclarationWithVisibility && d.visibility.name == "private")) when (d) {
                is IrSimpleFunction -> top[d.name.asString()] = signature(d) to f.packageFqName.asString()
                is IrProperty -> top[d.name.asString()] = "val ${d.name}: ${d.getter?.returnType?.let(::type) ?: "?"}" to f.packageFqName.asString()
                is IrClass -> top[d.name.asString()] = "class ${d.name}" to f.packageFqName.asString()
                else -> {}
            }
            if (home == null) continue
            val code = home.second
            val out = files.getOrPut(file) { ArrayList() }
            fun note(name: String, start: Int, text: String, t: IrType?, of: IrDeclaration?, declares: Boolean) {
                // The place of the name itself: an element begins at `val`, at an annotation, or at the receiver
                var at = code.code.indexOf(name, start.coerceAtLeast(0))
                if (at < 0 || at - start > 400) return
                while (at > 0 && code.code.getOrNull(at - 1)?.isJavaIdentifierPart() == true || code.code.getOrNull(at + name.length)?.isJavaIdentifierPart() == true) { at = code.code.indexOf(name, at + 1); if (at < 0 || at - start > 400) return }
                if (!code.copied(at)) return
                val p = code.source(at)
                if (!home.first.source.text.startsWith(name, p)) return
                val there = of?.fileOrNull?.let { job.units[it.fileEntry.name] to it.fileEntry.name }
                val target = if (there == null || of.startOffset < 0) -1 else there.first?.second?.source(place(there.first!!.second.code, of)) ?: place(texts.getOrPut(there.second) { runCatching { java.nio.file.Files.readString(java.nio.file.Path.of(there.second)) }.getOrDefault("") }, of)
                t?.let(::members)
                out.add(Known(p, p + name.length, name, text, t?.let { Types.name(it) } ?: "", there?.let { it.first?.first?.source?.file ?: it.second }, target, declares))
            }
            f.acceptVoidAll { e: IrElement ->
                when (e) {
                    is IrVariable -> if (!e.name.isSpecial) note(e.name.asString(), e.startOffset, "${if (e.isVar) "var" else "val"} ${e.name}: ${type(e.type)}", e.type, e, true)
                    is IrValueParameter -> if (!e.name.isSpecial && e.startOffset >= 0) note(e.name.asString(), e.startOffset, "${e.name}: ${type(e.type)}", e.type, e, true)
                    is IrSimpleFunction -> if (!e.name.isSpecial && e.startOffset >= 0 && (e.origin == IrDeclarationOrigin.DEFINED || e.origin == IrDeclarationOrigin.LOCAL_FUNCTION)) note(e.name.asString(), e.startOffset, signature(e), e.returnType, e, true)
                    is IrProperty -> if (e.startOffset >= 0) note(e.name.asString(), e.startOffset, "${if (e.isVar) "var" else "val"} ${e.name}: ${e.getter?.returnType?.let(::type) ?: "?"}", e.getter?.returnType, e, true)
                    is IrClass -> if (!e.name.isSpecial && e.startOffset >= 0) note(e.name.asString(), e.startOffset, "class ${e.name}", null, e, true)
                    is IrGetValue -> if (!e.symbol.owner.name.isSpecial && e.startOffset >= 0) note(e.symbol.owner.name.asString(), e.startOffset, "${e.symbol.owner.name}: ${type(e.type)}", e.type, e.symbol.owner, false)
                    is IrCall -> if (e.startOffset >= 0 && e.symbol.owner.parentClassOrNull?.name?.asString() !in OURS) {
                        val f1 = e.symbol.owner
                        val p = f1.correspondingPropertySymbol?.owner
                        val receiver = e.arguments.firstOrNull()?.takeIf { f1.dispatchReceiverParameter != null || f1.parameters.firstOrNull()?.kind == IrParameterKind.ExtensionReceiver }
                        val start = receiver?.endOffset?.takeIf { it > e.startOffset && it <= e.endOffset } ?: e.startOffset
                        if (p != null) note(p.name.asString(), start, "${if (p.isVar) "var" else "val"} ${p.name}: ${type(e.type)}", e.type, p, false)
                        else if (!f1.name.isSpecial) note(f1.name.asString(), start, signature(f1), e.type, f1, false)
                    }
                    else -> {}
                }
            }
        }
    }

    /** Where a declaration's name stands in the generated code. */
    private fun place(code: String, d: IrDeclaration): Int {
        val name = (d as? IrDeclarationWithName)?.name?.asString() ?: return d.startOffset
        val at = Regex("\\b" + Regex.escape(name) + "\\b").find(code, d.startOffset.coerceIn(0, code.length))?.range?.first ?: return d.startOffset
        return at
    }

    private fun members(t: IrType) {
        val c = Types.cls(t) ?: return
        val n = c.fqNameWhenAvailable?.asString() ?: return
        if (n in members) return
        val all = LinkedHashMap<String, Member>()
        members[n] = emptyList()
        for (x in listOf(c) + c.getAllSuperclasses()) for (d in runCatching { x.declarations.toList() }.getOrDefault(emptyList())) {
            if (d is IrDeclarationWithVisibility && d.visibility.name != "public") continue
            when (d) {
                is IrProperty -> d.getter?.returnType?.let { r -> all.putIfAbsent(d.name.asString(), Member(d.name.asString(), "${if (d.isVar) "var" else "val"} ${d.name}: ${type(r)}", Types.name(r), false)); if (x === c) members(r) }
                is IrSimpleFunction -> if (!d.name.isSpecial && !d.name.asString().startsWith("component") && d.name.asString() !in PLAIN && !d.isStatic) all.putIfAbsent(d.name.asString(), Member(d.name.asString(), signature(d), Types.name(d.returnType), true))
                else -> {}
            }
        }
        // The library's extensions that run on both sides
        val kind = Types.kind(t)
        for (k in Table.both.keys) if (k.startsWith("$kind.")) all.putIfAbsent(k.substring(2), Member(k.substring(2), "${k.substring(2)} (runs in the browser too)", "", true))
        members[n] = all.values.toList()
    }

    companion object {
        private val OURS = setOf("LynScope", "LynHtml") // what the first step writes, not the author
        private val PLAIN = setOf("equals", "hashCode", "toString", "wait", "notify", "notifyAll", "getClass", "finalize", "clone")

        fun type(t: IrType): String = t.render().replace(Regex("(?:[a-z][\\w]*\\.)+(?=[A-Z])"), "").replace("@[ParameterName(", "").replace(Regex("Function0<([^<>]+)>"), "() -> $1").replace(Regex("Function1<([^<>,]+), ([^<>]+)>"), "($1) -> $2")

        fun signature(f: IrSimpleFunction): String {
            val given = f.parameters.filter { it.kind == IrParameterKind.Regular }
            val on = f.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }?.let { type(it.type) + "." } ?: ""
            val rpc = if (f.hasAnnotation(FqName("dev.lyn.kotlin.Rpc"))) "@Rpc " else ""
            return "${rpc}fun $on${f.name}(${given.joinToString(", ") { "${it.name}: ${type(it.type)}${if (it.defaultValue != null) " = ..." else ""}" }}): ${type(f.returnType)}"
        }
    }
}
