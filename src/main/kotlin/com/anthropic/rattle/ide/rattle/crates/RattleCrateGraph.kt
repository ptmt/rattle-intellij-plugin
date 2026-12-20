package com.anthropic.rattle.ide.rattle.crates

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager

/**
 * The crates of the project and what each depends on: which crate a file is in, and what a crate name means there.
 *
 * The crates are read from the BUILD files of the content roots, and where there are none, from the `lib.rt` and
 * `main.rt` files ([RattleCrateModelBuilder]). The result is a [RattleCrateModel] that is kept until
 * [modificationTracker] changes, which it does when
 * - a BUILD, MODULE.bazel, WORKSPACE, REPO.bazel, `.bazelignore` or `.bzl` file changes, on the disk or in an editor;
 * - a `.rt` or `.rs` file, a directory or one of those files is created, deleted, moved or renamed: a new `lib.rt`
 *   is a crate, and a `glob` of a BUILD file may make a crate of any source file;
 * - the content roots of the project change.
 * It does not change when the text of a `.rt` file does, nor for files outside the content roots, in excluded
 * directories or in directories whose name starts with a dot.
 *
 * Nothing here needs the indexes, so the crates are there in dumb mode too. Call it in a read action: the model is
 * read from the virtual files, which then cannot change meanwhile. The first call after a change reads the BUILD
 * files again on the calling thread; only those whose text changed are parsed again.
 */
@Service(Service.Level.PROJECT)
class RattleCrateGraph(private val project: Project) : Disposable {
    private val changes = SimpleModificationTracker()
    private val sources = DocumentSources()

    /** The directories whose files can change the model: the content roots, and the Bazel repositories around them. */
    @Volatile
    private var watched: List<String> = emptyList()

    private val cached: CachedValue<RattleCrateModel> = CachedValuesManager.getManager(project).createCachedValue(
        { CachedValueProvider.Result.create(build(), changes, ProjectRootManager.getInstance(project)) },
        false,
    )

    init {
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any(::matters)) changes.incModificationCount()
            }
        })
        // a BUILD file that is being typed in counts before it is saved
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (isBuildFile(file.name) && isWatched(file.path)) changes.incModificationCount()
            }
        }, this)
    }

    /** Changes whenever [model] may give other crates than before. A value computed from the crates depends on it. */
    val modificationTracker: ModificationTracker = ModificationTracker {
        changes.modificationCount + ProjectRootManager.getInstance(project).modificationCount
    }

    /** The crates as they are now. Take it once for a computation that asks several questions, so that all the answers are of one state. */
    val model: RattleCrateModel get() = if (project.isDisposed) RattleCrateModel.EMPTY else cached.value

    /** See [RattleCrateModel.crates]. */
    val crates: Collection<RattleCrate> get() = model.crates

    /** See [RattleCrateModel.crateOf]. */
    fun crateOf(file: VirtualFile): RattleCrate? = model.crateOf(file)

    /** See [RattleCrateModel.cratesOf]. */
    fun cratesOf(file: VirtualFile): List<RattleCrate> = model.cratesOf(file)

    /** See [RattleCrateModel.cratesNamed]. */
    fun cratesNamed(name: String): List<RattleCrate> = model.cratesNamed(name)

    /** See [RattleCrateModel.libraryCrates]. */
    fun libraryCrates(): List<RattleCrate> = model.libraryCrates

    /** See [RattleCrateModel.libraryCrate]. */
    fun libraryCrate(name: String, near: VirtualFile? = null): RattleCrate? = model.libraryCrate(name, near)

    private fun build(): RattleCrateModel {
        val roots = contentRoots()
        watched = roots.map { it.path }
        val fileIndex = ProjectFileIndex.getInstance(project)
        val model = RattleCrateModelBuilder(roots, sources) { fileIndex.isExcluded(it) || fileIndex.isUnderIgnored(it) }.build()
        watched = (roots + model.workspaceRoots).map { it.path }.distinct()
        return model
    }

    /** The content roots that are not inside another one, or the directory of a project that has none. */
    private fun contentRoots(): List<VirtualFile> {
        val roots = ProjectRootManager.getInstance(project).contentRoots.filter { it.isValid && it.isDirectory }
        val outer = roots.filter { root -> roots.none { it != root && VfsUtilCore.isAncestor(it, root, true) } }
        return outer.ifEmpty { listOfNotNull(project.guessProjectDir()) }
    }

    private fun matters(event: VFileEvent): Boolean {
        val isRelevant = when (event) {
            is VFileContentChangeEvent -> isBuildFile(event.file.name) && isWatched(event.path)
            // an empty directory holds nothing yet; one that a refresh finds may hold a whole tree
            is VFileCreateEvent -> (if (event.isDirectory) !event.isEmptyDirectory else isBuildOrSourceFile(event.childName)) && isWatched(event.path)
            is VFileDeleteEvent -> (event.file.isDirectory || isBuildOrSourceFile(event.file.name)) && isWatched(event.path)
            is VFileCopyEvent -> (event.file.isDirectory || isBuildOrSourceFile(event.newChildName)) && isWatched(event.path)
            is VFileMoveEvent -> (event.file.isDirectory || isBuildOrSourceFile(event.file.name)) && (isWatched(event.oldPath) || isWatched(event.newPath))
            is VFilePropertyChangeEvent -> event.propertyName == VirtualFile.PROP_NAME && isWatched(event.path) &&
                (event.file.isDirectory || isBuildOrSourceFile(event.oldValue as? String) || isBuildOrSourceFile(event.newValue as? String))
            else -> false
        }
        if (!isRelevant) return false
        // what a build writes into an excluded directory is not a source
        val place = when (event) {
            is VFileCreateEvent -> event.parent
            is VFileDeleteEvent -> event.file.parent
            else -> event.file
        }
        return place == null || !place.isValid || !ProjectFileIndex.getInstance(project).isExcluded(place)
    }

    private fun isWatched(path: String): Boolean = watched.any { root ->
        path.startsWith(root) && (path.length == root.length || path[root.length] == '/') &&
            !path.substring(root.length).removeSuffix("/.bazelignore").contains("/.")
    }

    override fun dispose() {}

    /** Reads a file as its editor has it, when it has unsaved changes. */
    private class DocumentSources : StarlarkSources() {
        private data class Stamp(val isOfDocument: Boolean, val value: Long)

        override fun stamp(file: VirtualFile): Any =
            document(file)?.let { Stamp(true, it.modificationStamp) } ?: Stamp(false, file.modificationStamp)

        override fun text(file: VirtualFile): CharSequence? = document(file)?.immutableCharSequence ?: super.text(file)

        private fun document(file: VirtualFile): Document? = FileDocumentManager.getInstance().getCachedDocument(file)
    }

    companion object {
        private val BUILD_FILE_NAMES = setOf("BUILD", "BUILD.bazel", "MODULE.bazel", "WORKSPACE", "WORKSPACE.bazel", "REPO.bazel", ".bazelignore")

        fun getInstance(project: Project): RattleCrateGraph = project.service()

        /** A file whose text the crates are read from. */
        private fun isBuildFile(name: String): Boolean = name in BUILD_FILE_NAMES || name.endsWith(".bzl")

        /** A file whose coming or going can change the crates. */
        private fun isBuildOrSourceFile(name: String?): Boolean =
            name != null && (isBuildFile(name) || name.endsWith(".rt") || name.endsWith(".rs"))
    }
}
