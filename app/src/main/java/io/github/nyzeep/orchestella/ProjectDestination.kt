package io.github.nyzeep.orchestella

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** SAF IDs are opaque. A false answer by a provider without child support
 * cannot establish separation, so test a real direct child as a control. */
internal object ProjectDestination {
    private fun ambiguous(): Nothing = throw ProjectProblem("无法确认另存位置是否在原项目内。请选择其他文件提供方，或先恢复原目录的读取权限。")
    private fun inside(): Nothing = throw ProjectProblem("请选择原项目以外的文件夹，不能另存到原目录、别名或子目录。")

    fun check(context: Context, source: Uri, destination: Uri) {
        val from = source.authority ?: ambiguous()
        val to = destination.authority ?: ambiguous()
        if (from != to) {
            if (from.substringAfterLast('@').equals(to.substringAfterLast('@'), ignoreCase = true)) ambiguous()
            val pm = context.packageManager
            val provider = pm.resolveContentProvider(from, 0)
            val other = pm.resolveContentProvider(to, 0)
            if (provider != null && other != null && provider.packageName == other.packageName && provider.name == other.name) {
                ambiguous()
            }
            return
        }
        val resolver = context.contentResolver
        verify(source, destination, canonical = { resolver.canonicalize(it) }, descendant = { parent, child ->
            if (Build.VERSION.SDK_INT < 29) ambiguous()
            DocumentsContract.isChildDocument(resolver, parent, child)
        }) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(source, DocumentsContract.getTreeDocumentId(source))
            resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { cursor ->
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR) || !cursor.moveToFirst()) ambiguous()
                cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID))
            } ?: ambiguous()
        }
    }

    internal fun verify(source: Uri, destination: Uri, canonical: (Uri) -> Uri?,
                        descendant: (Uri, Uri) -> Boolean, control: () -> String) {
        try {
            val from = DocumentsContract.getTreeDocumentId(source)
            val to = DocumentsContract.getTreeDocumentId(destination)
            if (from == to) inside()
            val parent = DocumentsContract.buildDocumentUriUsingTree(source, from)
            val selected = DocumentsContract.buildDocumentUriUsingTree(destination, to)
            val original = canonical(parent)
            if (original != null && original == canonical(selected)) inside()
            if (descendant(parent, selected)) inside()
            val known = control()
            if (known == to) inside()
            if (known.isBlank() || known == from ||
                !descendant(parent, DocumentsContract.buildDocumentUriUsingTree(source, known))) ambiguous()
        } catch (e: ProjectProblem) {
            throw e
        } catch (_: Exception) { ambiguous() }
    }
}
