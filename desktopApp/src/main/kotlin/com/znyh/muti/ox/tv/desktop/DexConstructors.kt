package com.znyh.muti.ox.tv.desktop

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.SourceInterpreter
import org.objectweb.asm.tree.analysis.SourceValue
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files

internal fun repairDexConstructors(jar: File) {
    FileSystems.newFileSystem(jar.toPath()).use { zip ->
        val entries = Files.walk(zip.getPath("/")).use { files ->
            files.filter { it.toString().endsWith(".class") }.toList()
        }
        val classes = entries.associate { path ->
            val node = ClassNode()
            ClassReader(Files.readAllBytes(path)).accept(node, 0)
            node.name to (path to node)
        }
        val changed = mutableSetOf<ClassNode>()
        fun ensureConstructor(target: ClassNode, original: MethodInsnNode, arguments: Array<Type>): Boolean {
            val chain = generateSequence(target.superName) { classes[it]?.second?.superName }
                .take(classes.size + 1).takeWhile { it != original.owner }.toList()
            val parent = chain.lastOrNull()?.let { classes[it]?.second?.superName } ?: target.superName
            if (parent != original.owner) return false
            val types = (chain.asReversed().map { classes[it]?.second ?: return false } + target)
            for (type in types) {
                if (type.methods.any { it.name == "<init>" && it.desc == original.desc }) continue
                val constructor = type.visitMethod(
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, "<init>", original.desc, null, null,
                )
                constructor.visitCode()
                constructor.visitVarInsn(Opcodes.ALOAD, 0)
                var slot = 1
                for (argument in arguments) {
                    constructor.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), slot)
                    slot += argument.size
                }
                constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, type.superName, "<init>", original.desc, false)
                constructor.visitInsn(Opcodes.RETURN)
                constructor.visitMaxs(slot, slot)
                constructor.visitEnd()
                changed.add(type)
            }
            return true
        }

        // ART permits some optimized allocations to reuse an ancestor constructor directly.
        // JVM requires invokespecial to name the type of the uninitialized value.
        for ((_, node) in classes.values) {
            for (method in node.methods.toList()) {
                val instructions = method.instructions.toArray()
                if (instructions.none(::constructorCall) ||
                    method.name != "<init>" && instructions.none { it.opcode == Opcodes.NEW }) continue
                val interpreter = AllocationSource()
                val frames = Analyzer(interpreter).analyze(node.name, method)
                for ((index, instruction) in instructions.withIndex()) {
                    if (!constructorCall(instruction)) continue
                    val constructor = instruction as MethodInsnNode
                    val frame = frames[index] ?: continue
                    val arguments = Type.getArgumentTypes(constructor.desc)
                    val receiver = frame.stackSize - arguments.size - 1
                    if (receiver < 0) continue
                    val source = frame.getStack(receiver).insns.singleOrNull() ?: continue
                    val expected = when {
                        source is TypeInsnNode && source.opcode == Opcodes.NEW -> source.desc
                        source === interpreter.thisSource && method.name == "<init>" && constructor.owner != node.name ->
                            node.superName
                        else -> continue
                    }
                    if (expected == constructor.owner) continue
                    val target = classes[expected]?.second ?: continue
                    if (!ensureConstructor(target, constructor, arguments)) continue
                    constructor.owner = target.name
                    changed.add(node)
                }
            }
        }
        for (node in changed) {
            val writer = ClassWriter(0)
            node.accept(writer)
            Files.write(classes.getValue(node.name).first, writer.toByteArray())
        }
    }
}

private fun constructorCall(instruction: AbstractInsnNode): Boolean =
    instruction is MethodInsnNode && instruction.opcode == Opcodes.INVOKESPECIAL &&
        instruction.name == "<init>"

private class AllocationSource : SourceInterpreter(Opcodes.ASM9) {
    val thisSource = InsnNode(Opcodes.NOP)

    override fun copyOperation(instruction: AbstractInsnNode, value: SourceValue): SourceValue = value

    override fun newParameterValue(isInstanceMethod: Boolean, local: Int, type: Type): SourceValue =
        if (isInstanceMethod && local == 0) SourceValue(1, thisSource)
        else super.newParameterValue(isInstanceMethod, local, type)
}
