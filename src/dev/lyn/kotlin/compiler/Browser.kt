package dev.lyn.kotlin.compiler
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.util.dump
class Browser(val job: Job, val module: IrModuleFragment, val context: IrPluginContext) { fun run() { for (f in module.files) println(f.dump()) } }
