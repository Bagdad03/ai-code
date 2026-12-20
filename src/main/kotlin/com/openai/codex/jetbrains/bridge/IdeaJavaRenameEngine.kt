package com.openai.codex.jetbrains.bridge

import com.intellij.lang.java.JavaLanguage
import com.intellij.modcommand.ModCommand
import com.intellij.modcommand.ModUpdateFileText
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiReference
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.refactoring.rename.RenameUtil
import com.intellij.refactoring.rename.ResolvableCollisionUsageInfo
import com.intellij.util.containers.MultiMap

/** Java-specific adapter loaded only when the IDE's Java plugin is available. */
internal class IdeaJavaRenameEngine(private val project: Project) : JavaRenameEngine {
    override fun prepare(file: VirtualFile, newFileName: String): List<ModUpdateFileText> {
        if (!ProjectFileIndex.getInstance(project).isInSourceContent(file)) {
            renameProblem("The Java file must belong to an indexed project source root.")
        }
        val source = PsiManager.getInstance(project).findFile(file) as? PsiJavaFile
            ?: renameProblem("Select a Java source file in the project.")
        val target = source.classes.singleOrNull { it.name == file.nameWithoutExtension }
            ?: renameProblem("The original Java file must have a top-level class named ${file.nameWithoutExtension}.")
        val newName = newFileName.removeSuffix(".java")
        if (!RenameUtil.isValidName(project, target, newName)) renameProblem("The new file name is not a valid Java class name.")
        RenameUtil.checkRename(target, newName)

        val scope = GlobalSearchScope.projectScope(project)
        val processor = RenamePsiElementProcessor.forElement(target)
        val renames = linkedMapOf<PsiElement, String>(target to newName)
        processor.prepareRenaming(target, newName, renames, scope)
        val conflicts = MultiMap.create<PsiElement, String>()
        processor.findExistingNameConflicts(target, newName, conflicts, renames)
        val references = mutableListOf<PsiReference>()
        for ((element, name) in renames) {
            val usages = RenameUtil.findUsages(element, name, scope, false, false, renames)
            RenameUtil.addConflictDescriptions(usages, conflicts)
            for (usage in usages) {
                if (usage is ResolvableCollisionUsageInfo) {
                    renameProblem("IDEA found a name collision in ${usage.file?.name ?: file.name}. Resolve it before reviewing the rename.")
                }
                if (usage.isNonCodeUsage) continue
                val reference = usage.reference
                    ?: renameProblem("IDEA found a usage that cannot be represented in an editable diff.")
                // Constructor invocations written as this(), super() or Type::new
                // keep their keywords. The class reference gets its own usage.
                if (element != target && (reference.canonicalText in setOf("this", "super", "new") ||
                        (reference.element as? PsiMethodReferenceExpression)?.isConstructor == true)) continue
                references += reference
            }
        }
        if (!conflicts.isEmpty) renameProblem(conflicts.values().joinToString("\n"))

        // ModCommand supplies detached writable PSI for every affected file.
        // Its commands are read as previews only and are never executed.
        val command = ModCommand.psiUpdate(target) { _: PsiClass, updater ->
            val identifiers = renames.keys.filter { it.isPhysical }.map { element ->
                val identifier = (element as? PsiNameIdentifierOwner)?.nameIdentifier
                    ?: renameProblem("IDEA could not locate a declaration to rename.")
                updater.getWritable(identifier)
            }
            val copiedReferences = references
                .distinctBy { Triple(it.element.containingFile, it.rangeInElement.shiftRight(it.element.textRange.startOffset), it.javaClass) }
                .sortedByDescending { it.element.textRange.startOffset + it.rangeInElement.startOffset }
                .map { reference ->
                    val copy = updater.getWritable(reference.element)
                    copy.references.singleOrNull { it.javaClass == reference.javaClass && it.rangeInElement == reference.rangeInElement }
                        ?: renameProblem("IDEA could not copy a usage in ${copy.containingFile.name}.")
                }
            for (reference in copiedReferences) {
                if (!reference.element.isValid) renameProblem("IDEA found overlapping usages in the rename preview.")
                reference.handleElementRename(newName)
            }
            val factory = JavaPsiFacade.getElementFactory(project)
            for (identifier in identifiers) identifier.replace(factory.createIdentifier(newName))
        }
        val changes = command.unpack()
        if (changes.isEmpty() || changes.any { it !is ModUpdateFileText }) {
            renameProblem("IDEA could not build a complete text preview for this rename.")
        }
        return changes.filterIsInstance<ModUpdateFileText>()
    }

    override fun validateDeclaration(fileName: String, text: String): Boolean {
        val parsed = PsiFileFactory.getInstance(project).createFileFromText(fileName, JavaLanguage.INSTANCE, text) as? PsiJavaFile
            ?: return false
        val className = fileName.removeSuffix(".java")
        val target = parsed.classes.singleOrNull { it.name == className } ?: return false
        return parsed.classes.none { it != target && it.hasModifierProperty(PsiModifier.PUBLIC) } &&
            target.methods.filter { it.isConstructor }.all { it.name == className }
    }
}
