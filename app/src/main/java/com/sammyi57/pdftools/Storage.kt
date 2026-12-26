package com.sammyi57.pdftools

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

// Outputs live in the app's files folder ("PDF Tools", one level of folders) so they survive restarts; the cache can
// be purged by the OS. The same folder the Expo app used, so its files carry over.

data class Saved(val name: String, val path: String, val size: Long, val modified: Long)
data class Folder(val name: String, val path: String)

/** A file chosen as a tool's input: from the device (copied into the cache), from Files, or from Drive. */
@Serializable
data class Picked(val name: String, val path: String, val size: Long? = null)

object Store {
  /** Bumped on every change to saved files, so screens showing them read the folder again. */
  var version by mutableIntStateOf(0)
    private set

  fun changed() {
    version++
    syncSoon() // mirrored to Google Drive when sync is on
  }

  /** For changes sync itself made (downloads, deletions from Drive): show them, without syncing again. */
  fun refreshOnly() {
    version++
  }
}

private val BAD = Regex("[\\\\/:*?\"<>|]+")
fun cleanName(s: String) = s.replace(BAD, "_").trim()

private const val MAX_NAME = 255 // bytes in a file name, the limit on Android's file systems

/** `base` cut so that it, `room` more bytes (a " (2)") and ".ext" fit in a file name. Never cuts through a character. */
fun fitName(base: String, ext: String, room: Int = 8): String {
  val max = MAX_NAME - room - (if (ext.isEmpty()) 0 else ext.toByteArray().size + 1)
  if (base.toByteArray().size <= max) return base
  var end = 0
  var bytes = 0
  while (end < base.length) {
    val next = end + Character.charCount(base.codePointAt(end))
    bytes += base.substring(end, next).toByteArray().size
    if (bytes > max) break
    end = next
  }
  return base.substring(0, end).trim()
}

/** The name a file or folder from Drive (or another app) gets on the phone: the same one, unless Android can't store it. */
fun phoneName(name: String): String {
  val safe = name.replace('/', '_').replace('\u0000', '_')
  if (safe.isBlank() || safe == "." || safe == "..") return "_"
  if (safe.toByteArray().size <= MAX_NAME) return safe
  val ext = safe.substringAfterLast('.', "").takeIf { it.length <= 8 } ?: ""
  return if (ext.isEmpty()) fitName(safe, "") else "${fitName(safe.dropLast(ext.length + 1), ext)}.$ext"
}

private const val PART = ".part" // hidden half-copied files, which neither Files nor sync shows
private fun File.isPart() = name.startsWith(".") && name.endsWith(PART)

/** Puts tmp's content in dest's place in one step: if it fails or the app is killed, dest is still whole. Uses up tmp. */
fun replaceFile(tmp: File, dest: File) {
  if (!tmp.isFile) throw IOException("${tmp.name} is gone") // opening it below would make an empty one
  FileOutputStream(tmp, true).use { it.fd.sync() } // on disk before dest points at it
  if (tmp.renameTo(dest)) return
  val part = File(dest.absoluteFile.parentFile, ".${System.nanoTime()}$PART") // another disk: copy next to dest first
  try {
    tmp.copyTo(part)
    part.setLastModified(tmp.lastModified())
    if (!part.renameTo(dest)) throw IOException("Couldn't write ${dest.name}")
  } finally {
    part.delete()
  }
  tmp.delete()
}

private val TEMP = Regex("(redact|export|ocr|scan|marked|save|drive)-.*")

/** Clears out picked copies and temporary outputs from days ago, except those a tool left unfinished still needs. */
fun pruneCache() {
  val draft = try {
    File(appContext.filesDir, "tool-draft.json").let { if (it.exists()) it.readText() else "" }
  } catch (_: Exception) {
    return // can't tell what's still needed
  }
  val old = System.currentTimeMillis() - 3 * 86_400_000L
  val cache = appContext.cacheDir
  val temp = listOf("picked", "unlocked", "drive", "doc-scans").flatMap { File(cache, it).listFiles()?.toList() ?: emptyList() } +
    (cache.listFiles()?.filter { it.isFile && TEMP.matches(it.name) } ?: emptyList()) +
    rootFolder().walk().maxDepth(2).filter { it.isFile && it.isPart() }
  for (f in temp) if (f.lastModified() < old && f.name !in draft) f.deleteRecursively()
}

fun rootFolder(): File = File(appContext.filesDir, "PDF Tools").apply { mkdirs() }

fun createFolder(name: String): Folder {
  val clean = fitName(cleanName(name), "").ifEmpty { "New Folder" }
  var d = File(rootFolder(), clean)
  var i = 2
  while (d.exists()) d = File(rootFolder(), "$clean (${i++})")
  d.mkdirs()
  Store.changed()
  return Folder(d.name, d.path)
}

fun listFolders(): List<Folder> = rootFolder().listFiles()?.filter { it.isDirectory }?.map { Folder(it.name, it.path) }
  ?.sortedBy { it.name.lowercase() } ?: emptyList()

/** Throws a UserError when the name is taken or can't be used. */
fun renameFolder(path: String, newName: String) {
  val clean = fitName(cleanName(newName), "")
  val d = File(path)
  if (clean.isEmpty() || !d.exists() || d.name == clean) return
  if (clean == "." || clean == "..") fail(str(R.string.files_err_bad_folder_name))
  val target = File(rootFolder(), clean)
  if (target.exists()) fail(str(R.string.files_err_folder_exists, clean))
  if (!d.renameTo(target)) fail(str(R.string.files_something_wrong))
  relinkFolder(d.path, target.path)
  Store.changed()
}

private fun insideRoot(path: String) = File(path).canonicalPath.startsWith(rootFolder().canonicalPath + File.separator)

/** A file in the app's own Files (not a copy of something opened from another app or the phone's storage). */
fun inFiles(path: String) = insideRoot(path)

// Only ever deletes inside the app's "PDF Tools" folder: never a file the user picked from their own storage.
fun removeFolder(path: String) {
  if (!insideRoot(path)) return
  File(path).deleteRecursively()
  Store.changed()
}

fun removeFile(path: String) {
  if (!insideRoot(path)) return
  File(path).delete()
  Store.changed()
}

fun clearFiles() {
  rootFolder().deleteRecursively()
  rootFolder()
  Store.changed()
}

// Never overwrites: "Report-merged.pdf" becomes "Report-merged (2).pdf" if taken.
private fun freeFile(base: String, ext: String, dir: File = rootFolder()): File {
  dir.mkdirs()
  val clean = fitName(cleanName(base), ext).ifEmpty { "document" }
  var f = File(dir, "$clean.$ext")
  var i = 2
  while (f.exists()) f = File(dir, "$clean (${i++}).$ext")
  return f
}

// Moves tmp in under a free name. One at a time, so two saves can't settle on the same name.
private fun place(tmp: File, base: String, ext: String, dir: File): File = synchronized(Store) {
  freeFile(base, ext, dir).also { replaceFile(tmp, it); unlinkPdf(it.path) }
}

private fun moveInto(f: File, dir: File): File {
  val dot = f.name.lastIndexOf('.')
  return place(f, if (dot > 0) f.name.substring(0, dot) else f.name, if (dot > 0) f.name.substring(dot + 1) else "pdf", dir)
}

fun moveFile(path: String, folderPath: String) {
  val f = File(path).takeIf { it.exists() } ?: return
  val to = try { moveInto(f, File(folderPath)) } catch (_: IOException) { return } // it stays where it was
  relinkPdf(path, to.toSaved()) // a scan's PDF stays linked to its scan wherever it goes
  Store.changed()
}

fun moveFileToRoot(path: String) = moveFile(path, rootFolder().path)

private fun File.toSaved() = Saved(name, path, length(), lastModified())

/** Throws when it can't be written (a full disk), leaving nothing half-written in Files. */
fun saveBytes(base: String, ext: String, bytes: ByteArray, folder: String? = null): Saved {
  val tmp = File(appContext.cacheDir, "save-${System.nanoTime()}")
  val f = try {
    tmp.writeBytes(bytes)
    place(tmp, base, ext, folder?.let(::File) ?: rootFolder())
  } finally {
    tmp.delete()
  }
  Store.changed()
  if (ext == "pdf") Star.made()
  return f.toSaved()
}

// Asks once for a GitHub star, after the fifth PDF made in the app. Settings links there any time.
object Star {
  const val ACCOUNT = "sammyZi"
  const val REPO = "https://github.com/$ACCOUNT/pdf-tools"
  private const val AFTER = 5
  private val file get() = File(appContext.filesDir, "star.txt") // "<PDFs made> <asked 0/1>"
  var ask by mutableStateOf(false)

  @Synchronized fun made() = try {
    val (n, asked) = (file.takeIf { it.exists() }?.readText()?.trim()?.split(" ") ?: listOf("0", "0")).map { it.toIntOrNull() ?: 0 }
    val now = asked == 0 && n + 1 >= AFTER
    if (now) ask = true
    file.writeText("${n + 1} ${if (asked == 1 || now) 1 else 0}")
  } catch (_: Exception) {}
}

/** saveBytes() for output already written to the cache: moved in under a free name. */
fun adoptTemp(tmp: File, base: String, ext: String, folder: String? = null): Saved {
  val f = place(tmp, base, ext, folder?.let(::File) ?: rootFolder())
  Store.changed()
  if (ext == "pdf") Star.made()
  return f.toSaved()
}

/** Keeps the extension; a name that's taken gets " (2)" like any save. Returns the file under its new name, or throws a UserError. */
fun renameFile(f: Saved, newName: String): Saved {
  val ext = f.name.substringAfterLast('.', "pdf")
  val base = newName.trim().replace(Regex("\\.${Regex.escape(ext)}$", RegexOption.IGNORE_CASE), "")
  if (base.isEmpty() || "${fitName(cleanName(base), ext)}.$ext" == f.name) return f
  val src = File(f.path)
  val dest = synchronized(Store) { freeFile(base, ext, src.parentFile ?: rootFolder()).takeIf { src.renameTo(it) } }
    ?: fail(str(R.string.files_something_wrong))
  unlinkPdf(dest.path)
  Store.changed() // Drive sync spots the same content under a new name and renames it there too
  return f.copy(name = dest.name, path = dest.path)
}

fun listFiles(folder: String? = null): List<Saved> =
  (folder?.let(::File) ?: rootFolder()).listFiles()?.filter { it.isFile && !it.isPart() }?.map { it.toSaved() }?.sortedByDescending { it.modified } ?: emptyList()

/** Every file across the root and all folders (for global search), newest first. */
fun listAllFiles(): List<Saved> = (listFiles() + listFolders().flatMap { listFiles(it.path) }).sortedByDescending { it.modified }

/** Preview outputs live in the cache and are pruned, so nothing lands in Files until the user runs the tool. */
fun saveTemp(name: String, bytes: ByteArray): File {
  val d = File(appContext.cacheDir, "preview").apply { mkdirs() }
  // Older previews are pruned, not wiped: the part the user is still reading in their PDF app must not vanish.
  d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(6)?.forEach { it.delete() }
  return File(d, "${System.currentTimeMillis()}-${cleanName(name)}").apply { writeBytes(bytes) }
}

private val MIME = mapOf(
  "pdf" to "application/pdf", "zip" to "application/zip", "jpg" to "image/jpeg",
  "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
)

fun mimeOf(name: String) = MIME[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

private fun contentUri(file: File): Uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", file)

/** Shares through the system sheet. */
fun share(path: String, name: String = File(path).name) {
  val send = Intent(Intent.ACTION_SEND).apply {
    type = mimeOf(name)
    putExtra(Intent.EXTRA_STREAM, contentUri(File(path)))
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }
  val ctx = hostActivity ?: appContext
  ctx.startActivity(Intent.createChooser(send, null).apply { if (ctx === appContext) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
}

/** PDFs open in the app's own viewer where the phone supports it; everything else goes to the phone's app for it. */
fun openFile(path: String, name: String = File(path).name) {
  val inApp = Viewer.open
  if (name.lowercase().endsWith(".pdf") && Viewer.supported && inApp != null) return inApp(path, name)
  openExternally(path, name)
}

/** Hands the file to whichever app the phone uses for its type. ZIPs (and phones with no PDF app) get the share sheet. */
fun openExternally(path: String, name: String = File(path).name) {
  if (name.lowercase().endsWith(".zip")) return share(path, name)
  val view = Intent(Intent.ACTION_VIEW).apply {
    setDataAndType(contentUri(File(path)), mimeOf(name))
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }
  val ctx = hostActivity ?: appContext
  // When PDF Tools is the default PDF app, a plain "view" would come straight back here: offer every other app instead.
  val pick = if (mimeOf(name) != "application/pdf") view
  else Intent.createChooser(view, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(appContext, "com.sammyi57.pdftools.PdfHandler")))
  try {
    ctx.startActivity(pick.apply { if (ctx === appContext) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
  } catch (_: ActivityNotFoundException) {
    share(path, name)
  }
}

fun openUrl(url: String) {
  try {
    hostActivity?.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
  } catch (_: ActivityNotFoundException) {}
}

fun shareText(text: String) {
  hostActivity?.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }, null))
}

private fun displayName(uri: Uri): String? = try {
  appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
    if (c.moveToFirst()) c.getString(0) else null
  }
} catch (_: Exception) {
  null
}

/** Copies a picked document into the cache, so tools read an ordinary file however the picker handed it over. */
private fun copyIn(uri: Uri, fallback: String): Picked? {
  // A file:// link has no display name, only its path; a content:// one's last segment is often just a number.
  val name = displayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { '.' in it } ?: fallback
  val dir = File(appContext.cacheDir, "picked/${System.nanoTime()}").apply { mkdirs() }
  val out = File(dir, phoneName(cleanName(name).ifEmpty { fallback }))
  return try {
    appContext.contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } } ?: return null
    Picked(name, out.path, out.length())
  } catch (_: Exception) {
    null
  }
}

/** A PDF another app handed to us ("Open with", Share): set by MainActivity, shown in the viewer once the app is up. */
object Incoming {
  var uri by androidx.compose.runtime.mutableStateOf<Uri?>(null)
}

suspend fun importIncoming(uri: Uri): Picked? = withContext(Dispatchers.IO) { copyIn(uri, "document.pdf") }

/** The system document picker for PDFs. Empty when closed. */
suspend fun pickPdfs(multi: Boolean): List<Picked> {
  val types = arrayOf("application/pdf")
  val uris = if (multi) awaitResult(ActivityResultContracts.OpenMultipleDocuments(), types)
  else listOfNotNull(awaitResult(ActivityResultContracts.OpenDocument(), types))
  return withContext(Dispatchers.IO) { uris.mapNotNull { copyIn(it, "document.pdf") } } // a big PDF must not copy on the main thread
}

/** The system photo picker, with sideways photos turned upright. Empty when closed. */
suspend fun pickImages(multi: Boolean): List<Picked> {
  val req = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
  val uris = if (multi) awaitResult(ActivityResultContracts.PickMultipleVisualMedia(), req)
  else listOfNotNull(awaitResult(ActivityResultContracts.PickVisualMedia(), req))
  return withContext(Dispatchers.IO) { uris.mapNotNull { copyIn(it, "image.jpg")?.let(::upright) } }
}

private const val MAX_TURN_PIXELS = 16_000_000L // decoded to turn it, a photo takes 4 bytes a pixel, twice

// Cameras save photos as the sensor sees them plus a note (EXIF) on how to turn them, which most of the app's image code
// doesn't read. Writes the photo out turned, without the note. JPEG only: other formats keep theirs.
private fun upright(p: Picked): Picked {
  if (mimeOfPicked(p.path) != "image/jpeg") return p
  val out = File(p.path)
  val tmp = File(out.parentFile, "upright.tmp")
  return try {
    val turn = Matrix()
    when (ExifInterface(p.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.setScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> turn.setRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.setScale(1f, -1f)
      ExifInterface.ORIENTATION_TRANSPOSE -> { turn.setRotate(90f); turn.postScale(-1f, 1f) }
      ExifInterface.ORIENTATION_ROTATE_90 -> turn.setRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> { turn.setRotate(-90f); turn.postScale(-1f, 1f) }
      ExifInterface.ORIENTATION_ROTATE_270 -> turn.setRotate(-90f)
      else -> return p
    }
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(p.path, o)
    var sample = 1
    while (o.outWidth.toLong() * o.outHeight / (sample * sample) > MAX_TURN_PIXELS) sample *= 2
    val bmp = BitmapFactory.decodeFile(p.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return p
    val turned = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, turn, true)
    if (turned !== bmp) bmp.recycle()
    val ok = tmp.outputStream().use { turned.compress(Bitmap.CompressFormat.JPEG, 93, it) }
    turned.recycle()
    if (!ok) return p
    replaceFile(tmp, out)
    p.copy(size = out.length())
  } catch (_: Exception) {
    p
  } catch (_: OutOfMemoryError) {
    p
  } finally {
    tmp.delete()
  }
}

fun mimeOfPicked(path: String): String? = try {
  val head = File(path).inputStream().use { s -> ByteArray(4).also { s.read(it) } }
  when {
    head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "image/png"
    head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> "image/jpeg"
    else -> null
  }
} catch (_: Exception) {
  null
}

/**
 * Copies a saved file to a folder the user picks (Downloads, an SD card…). Returns that folder's name, or "" if the
 * picker was closed. Android adds " (1)" itself when the name is taken there.
 */
suspend fun saveToDevice(f: Saved): String {
  val tree = awaitResult(ActivityResultContracts.OpenDocumentTree(), null) ?: return ""
  val cr = appContext.contentResolver
  val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
  withContext(Dispatchers.IO) {
    val doc = DocumentsContract.createDocument(cr, parent, mimeOf(f.name), f.name) ?: error(str(R.string.files_cant_save_there))
    (cr.openOutputStream(doc) ?: error(str(R.string.files_cant_save_there))).use { out -> File(f.path).inputStream().use { it.copyTo(out) } }
  }
  return Uri.decode(tree.toString()).split('/', ':').lastOrNull { it.isNotEmpty() } ?: str(R.string.files_your_folder) // …/tree/primary:Download -> Download
}

/** Save as Word doc / Save as JPEG: converted, then moved in next to the PDF (not synced: Drive sync is PDFs only). */
fun exportAs(pdf: Saved, toWord: Boolean): Saved {
  val tmp = if (toWord) pdfToDocx(pdf.path) else pdfToJpeg(pdf.path)
  val dir = File(pdf.path).parentFile ?: rootFolder()
  val f = place(tmp, pdf.name.replace(Regex("\\.pdf$", RegexOption.IGNORE_CASE), ""), tmp.extension, dir)
  Store.changed()
  return f.toSaved()
}
