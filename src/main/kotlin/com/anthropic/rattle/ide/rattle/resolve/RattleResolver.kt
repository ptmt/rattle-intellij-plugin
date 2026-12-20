package com.anthropic.rattle.ide.rattle.resolve

import com.anthropic.rattle.ide.rattle.RattleFileType
import com.anthropic.rattle.ide.rattle.index.RattleDeclarationIndex
import com.anthropic.rattle.ide.rattle.lexer.RattleTokenTypes
import com.anthropic.rattle.ide.rattle.psi.*
import com.anthropic.rattle.ide.rattle.types.RattleTypeInference
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.RecursionManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

/**
 * What a name refers to. [exact] tells how it was found: by the rules of the language (a scope, an import,
 * a member of what stands before the name), or only by looking for declarations with that name.
 */
internal class Resolution(val targets: List<PsiElement>, val exact: Boolean, private val hasMoreByName: Boolean = false) {
    /**
     * True when the name can be counted as a usage of its targets. A name found only by name counts when no other
     * declaration has it; otherwise renaming one `len` would rewrite the calls of every other `len`.
     */
    val isReliable: Boolean get() = targets.isNotEmpty() && (exact || (targets.size == 1 && !hasMoreByName))

    companion object {
        val NONE = Resolution(emptyList(), false)
    }
}

/**
 * What the references of the plugin answer. A path is resolved by names ([RattleNameResolution]) and, for
 * type-relative paths (`Vec::new`, `Self::Item`), by type inference ([RattleTypeInference]); the answer is
 * exact when names or types decide it. Where they do not, this falls back to a guess, and says so:
 * 1. a member of a type that types do not tell is looked for in the `impl` blocks of the file of the type,
 *    see [guessTypeRelative];
 * 2. a name that nothing declares where it stands (or a method/field on an unknown receiver) is looked for
 *    among the declarations of the project with that name, when there are few enough of them to tell.
 */
internal object RattleResolver {
    /** More files than this with a name mean that a guess by name says nothing; it is then not made. */
    private const val MAX_FILES_TO_GUESS_IN = 12

    /** Where a path stands, which says what kinds of things its last name can mean. */
    private enum class Context { TYPE, VALUE, STRUCT, MACRO, IMPORT, MODULE, CONTAINER, ATTRIBUTE, ANY }

    /** What the segment of [path] refers to; its qualifier is a path of its own. */
    fun resolve(path: RattlePath): Resolution {
        val dependencies = { arrayOf<Any>(PsiModificationTracker.MODIFICATION_COUNT, RattleNameResolutionImpl.getInstance(path.project).structureTracker) }
        return RattleCycles.cached(path, RESOLUTION, Resolution.NONE, dependencies) { resolvePath(path) }
    }

    private val RESOLUTION: com.intellij.openapi.util.Key<com.intellij.psi.util.CachedValue<Resolution>> =
        com.intellij.openapi.util.Key.create("rattle.reference.resolution")

    /** The method that `receiver.name(...)` calls, or the field that `receiver.name` reads. */
    fun resolveMember(member: PsiElement): Resolution {
        // The types of the body say which member it is. Where they do not, the name alone is a guess.
        val byType = com.anthropic.rattle.ide.rattle.types.RattleTypeInference.resolveMember(member)
        if (byType != null && byType.targets.isNotEmpty()) return Resolution(byType.targets, true)
        val isReceiverKnown = byType?.isReceiverKnown == true
        return when (member) {
            is RattleMethodCallExpr -> {
                val name = member.methodName ?: return Resolution.NONE
                if (!isReceiverKnown) return guess(member, name, ::isMethod)
                // The type is known and has no such method of its own, so only a trait can give it.
                val ofTraits = guess(member, name) { isMethod(it) && it.parent?.parent is RattleTraitItem }
                Resolution(ofTraits.targets, exact = false, hasMoreByName = true)
            }
            is RattleFieldExpr -> {
                val name = member.fieldName ?: return Resolution.NONE
                if (isReceiverKnown) Resolution.NONE else guess(member, name) { it is RattleFieldDecl }
            }
            else -> Resolution.NONE
        }
    }

    /** The field that a `name: value` or a shorthand names in a struct literal or a struct pattern. */
    fun resolveField(field: PsiElement): Resolution {
        val (owner, name) = when (field) {
            is RattleStructLiteralField -> field.structLiteral?.path to field.fieldName
            is RattlePatField -> field.patStruct?.path to field.fieldName
            else -> return Resolution.NONE
        }
        if (name == null) return Resolution.NONE
        com.anthropic.rattle.ide.rattle.types.RattleTypeInference.resolveField(field)?.let { return Resolution(listOf(it), true) }
        val fields = owner?.let { fieldsOf(it, name) } ?: emptyList()
        return if (fields.isNotEmpty()) Resolution(fields, true) else guess(field, name) { it is RattleFieldDecl }
    }

    /**
     * The parameter, the binding or `self` called [name] that is seen at [context]. The AnTT text of a contract
     * names them: `requires { HasFields table.now variant.now.fields }`.
     */
    fun localDeclaration(context: PsiElement, name: String): PsiElement? =
        RattleScopes.resolve(context, name) { it is RattlePatBinding || it is RattleSelfParam }

    /** The parameters, bindings and generic parameters that are seen at [position], the nearest first. */
    fun localsVisibleAt(position: PsiElement): List<RattleNamedElement> = RattleScopes.visibleLocals(position)

    fun itemsInFile(file: RattleFile, name: String?): List<RattleNamedElement> {
        val declarations = RattleDeclarationIndex.declarationsIn(file)
        return if (name == null) declarations.all else declarations.named(name)
    }

    fun itemsInProject(project: Project, name: String?): List<RattleNamedElement> {
        val scope = GlobalSearchScope.projectScope(project)
        val files = if (name == null) {
            FileTypeIndex.getFiles(RattleFileType, scope)
        } else {
            RattleDeclarationIndex.filesDeclaring(name, scope)
        }
        return rattleFiles(project, files).flatMap { itemsInFile(it, name) }
    }

    // ---- paths ------------------------------------------------------------------------------------------------

    private fun resolvePath(path: RattlePath): Resolution {
        val names = RattleNameResolutionImpl.getInstance(path.project)
        return when (val resolved = names.resolvePath(path)) {
            is RattlePathResolution.Resolved -> Resolution(resolved.targets, true)
            // a type with no declaration: the name is known, and there is nothing to go to
            is RattlePathResolution.Primitive -> Resolution.NONE
            is RattlePathResolution.SelfType -> Resolution(selfTargets(resolved.owner), true)
            RattlePathResolution.TypeRelative -> typeRelative(path)
            RattlePathResolution.Unresolved -> guessUnresolved(path, names)
        }
    }

    /**
     * A member of a type: `Type::name`, `Self::name`, `<T>::name`, `T::name`. Name resolution stops there, since
     * only types can tell what the name is. Inside a body the inference of the body answers, and its answer is
     * exact. Where it has none (a path outside a body, a type that is not known) see [guessTypeRelative].
     */
    private fun typeRelative(path: RattlePath): Resolution {
        val targets = RattleTypeInference.resolveTypeRelativePath(path)
        return if (targets.isNotEmpty()) Resolution(targets, true) else guessTypeRelative(path)
    }

    /**
     * A member of a type that types do not tell. This looks where the old resolver did: among the items of the
     * `impl` or the trait around the path for `Self`, among the variants of an enum, among the items of the
     * `impl` blocks that stand in the file of the type, among the items of a trait, and then among the
     * declarations of the project with that name. Its answer is never exact.
     */
    private fun guessTypeRelative(path: RattlePath): Resolution {
        val name = path.referenceName ?: return Resolution.NONE
        val accepts = acceptorOf(contextOf(path))
        val typeQualifier = path.typeQualifier
        val owner = if (typeQualifier != null) {
            typeQualifier.traitRef ?: (typeQualifier.typeRef as? RattlePathType)?.path
        } else {
            RattleNameResolutionImpl.getInstance(path.project).qualifierOf(path)
        }
        val qualifier = owner?.let(::resolve) ?: Resolution.NONE
        if (owner != null && isSelfType(owner)) {
            // the items of the `impl` or the trait around the path come before those of its type
            val own = PsiTreeUtil.getParentOfType(path, RattleImplItem::class.java, RattleTraitItem::class.java)
                ?.let { membersNamed(it, name) }?.filter(accepts) ?: emptyList()
            if (own.isNotEmpty()) return Resolution(own, false)
        }
        return memberOf(qualifier, name, accepts, path)
    }

    /**
     * A name that the scopes, the modules, the crates and the preludes do not have: an item that a macro writes,
     * an item of a module that is not read, a mistake. The declarations of the project with that name are
     * offered, and never as an exact answer.
     */
    private fun guessUnresolved(path: RattlePath, names: RattleNameResolutionImpl): Resolution {
        val name = path.referenceName ?: return Resolution.NONE
        val context = contextOf(path)
        if (context == Context.ATTRIBUTE || path.isKeyword) return Resolution.NONE
        val accepts = acceptorOf(context)
        val qualifier = names.qualifierOf(path)
        if (qualifier != null) {
            val container = resolve(qualifier)
            // the qualifier is a guess itself: its members are looked up where it leads
            if (!container.exact && container.targets.isNotEmpty()) {
                val members = container.targets.flatMap { target ->
                    if (target is RattleFile || target is RattleModItem) names.membersOfModule(target, name) else membersNamed(target, name)
                }.filter(accepts)
                if (members.isNotEmpty()) return Resolution(members.distinct(), false)
            }
            val isOfModule = container.isReliable && container.targets.all { it is RattleModItem || it is RattleFile }
            return guess(path, name) { item -> accepts(item) && if (isOfModule) isFreeItem(item) else item !is RattleFieldDecl }
        }
        if (path.hasColonColon) return Resolution.NONE
        return guess(path, name) { accepts(it) && isFreeItem(it) }
    }

    private fun isSelfType(path: RattlePath): Boolean =
        path.qualifier == null && path.referenceNameElement?.node?.elementType == RattleTokenTypes.KW_SELF_TYPE

    /** What `Self` means: the type that the `impl` around it is for when that is found, or else the `impl` or trait. */
    private fun selfTargets(holder: PsiElement): List<PsiElement> {
        if (holder is RattleImplItem) {
            val type = (holder.typeRef as? RattlePathType)?.path?.let(::resolve)
            if (type != null && type.isReliable) return type.targets
        }
        return listOf(holder)
    }

    private fun contextOf(path: RattlePath): Context = when (val parent = path.parent) {
        is RattlePath -> Context.CONTAINER
        is RattlePathType, is RattleTypeBound, is RattleImplItem, is RattleTypeQualifier -> Context.TYPE
        is RattlePathExpr, is RattlePatPath, is RattlePatTupleStruct -> Context.VALUE
        is RattleStructLiteral, is RattlePatStruct -> Context.STRUCT
        is RattleMacroCall -> Context.MACRO
        is RattleUseTree -> if (parent.useGroup != null || parent.isStar) Context.CONTAINER else Context.IMPORT
        is RattleVisibility -> Context.MODULE
        is RattleAttribute -> Context.ATTRIBUTE
        else -> Context.ANY
    }

    private fun acceptorOf(context: Context): (PsiElement) -> Boolean = when (context) {
        Context.TYPE -> { it -> isTypeDeclaration(it) || it is RattleConstParam }
        Context.VALUE -> { it ->
            it is RattlePatBinding || it is RattleSelfParam || it is RattleConstParam || it is RattleFnItem ||
                it is RattleConstItem || it is RattleStaticItem || it is RattleStructItem || it is RattleEnumVariant
        }
        Context.STRUCT -> { it -> it is RattleStructItem || it is RattleEnumVariant || it is RattleTypeAliasItem || it is RattleTypeParam }
        Context.MACRO -> { it -> it is RattleMacroDef }
        Context.MODULE -> { it -> it is RattleModItem || it is RattleFile }
        Context.CONTAINER -> ::isContainer
        Context.IMPORT -> { it -> it !is RattleLocalElementImpl }
        Context.ANY, Context.ATTRIBUTE -> { it -> it !is RattleLabelDecl && it !is RattleLifetimeParam }
    }

    // ---- members ----------------------------------------------------------------------------------------------

    /** `qualifier::name` for a qualifier that is a type. When it does not declare the name, the name alone is the guess. */
    private fun memberOf(qualifier: Resolution, name: String, accepts: (PsiElement) -> Boolean, context: PsiElement): Resolution {
        val found = qualifier.targets.flatMap { membersNamed(it, name) }.filter(accepts)
        if (found.isNotEmpty()) return Resolution(found.distinct(), false)
        return guess(context, name) { item -> accepts(item) && item !is RattleFieldDecl }
    }

    /**
     * The variants of an enum and the items of a trait or an `impl` called [name]. A type has the items of the
     * `impl` blocks of its own file; those of other files wait for the stage that knows types.
     */
    private fun membersNamed(declaration: PsiElement, name: String): List<RattleNamedElement> = when (declaration) {
        is RattleTraitItem -> named(declaration.members, name)
        is RattleImplItem -> named(declaration.members, name)
        is RattleEnumItem -> declaration.variants.filter { it.name == name }.ifEmpty { implItems(declaration, name) }
        is RattleStructItem, is RattleTypeAliasItem -> implItems(declaration as RattleNamedElement, name)
        else -> emptyList()
    }

    private fun implItems(type: RattleNamedElement, name: String): List<RattleNamedElement> {
        val typeName = type.name ?: return emptyList()
        val file = type.containingFile as? RattleFile ?: return emptyList()
        val impls = RattleDeclarationIndex.declarationsIn(file).implsOf(typeName)
        // what the type declares itself comes before what a trait gives it
        val inherent = impls.filter { it.traitRef == null }.flatMap { named(it.members, name) }
        return inherent.ifEmpty { impls.flatMap { named(it.members, name) } }
    }

    private fun named(items: List<RattleItem>, name: String): List<RattleNamedElement> =
        items.filterIsInstance<RattleNamedElement>().filter { it.name == name }

    /** The fields called [name] of the struct or the variant that [owner] names. */
    private fun fieldsOf(owner: RattlePath, name: String): List<RattleFieldDecl> {
        val declarations = resolve(owner).takeIf { it.isReliable }?.targets ?: return emptyList()
        return declarations.flatMap { declaration ->
            when (declaration) {
                is RattleFieldsOwner -> declaration.fields
                is RattleTypeAliasItem -> {
                    val aliased = (declaration.typeRef as? RattlePathType)?.path?.let(::resolve)?.takeIf { it.isReliable }
                    aliased?.targets?.filterIsInstance<RattleFieldsOwner>()?.flatMap { it.fields } ?: emptyList()
                }
                else -> emptyList()
            }
        }.filter { it.name == name }
    }

    // ---- by name ----------------------------------------------------------------------------------------------

    /**
     * The declarations of the project called [name] that [accepts] lets through, those of the file of [context]
     * first. A name that too many files declare is left unresolved: the list would not say which one is meant.
     */
    private fun guess(context: PsiElement, name: String, accepts: (RattleNamedElement) -> Boolean): Resolution {
        val project = context.project
        val files = RattleDeclarationIndex.filesDeclaring(name, GlobalSearchScope.projectScope(project))
        val own = context.containingFile?.originalFile
        if (files.size > MAX_FILES_TO_GUESS_IN) {
            // too many to tell, but one in this very file is still worth offering
            val inFile = (own as? RattleFile)?.let { itemsInFile(it, name).filter(accepts) } ?: emptyList()
            return if (inFile.isEmpty()) Resolution.NONE else Resolution(inFile, exact = false, hasMoreByName = true)
        }
        val targets = rattleFiles(project, files).flatMap { itemsInFile(it, name) }.filter(accepts)
            .sortedBy { if (it.containingFile == own) 0 else 1 }
        return Resolution(targets, false)
    }

    private fun isContainer(item: PsiElement): Boolean =
        item is RattleModItem || item is RattleFile || isTypeDeclaration(item)

    private fun isTypeDeclaration(item: PsiElement): Boolean =
        item is RattleStructItem || item is RattleEnumItem || item is RattleTraitItem ||
            item is RattleTypeAliasItem || item is RattleTypeParam

    private fun isAssociated(item: PsiElement): Boolean =
        item.parent?.parent.let { it is RattleImplItem || it is RattleTraitItem }

    private fun isMethod(item: PsiElement): Boolean = item is RattleFnItem && isAssociated(item)

    /** What a plain name can mean: not a field, and not an item of an `impl` or a `trait`. */
    private fun isFreeItem(item: PsiElement): Boolean = item !is RattleFieldDecl && !isAssociated(item)

    private fun rattleFiles(project: Project, files: Collection<VirtualFile>): List<RattleFile> {
        val psiManager = PsiManager.getInstance(project)
        return files.mapNotNull { psiManager.findFile(it) as? RattleFile }
    }

    private val PRELUDE_LIBRARIES = listOf("std", "core")
}
