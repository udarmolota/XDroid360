package com.udarmolota.xdroid360;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Locale;

/**
 * The launcher's files in the system's file manager (Files, or any app that opens documents), as
 * Zomdroid's "Manage storage" has it: the games' folders (instances, with their game files, saves,
 * mods and logs) live in Android/data, which Android 11 and later hide from file managers. A
 * document's id is its absolute path; nothing outside the app's own external files folders (the
 * phone's, and each SD card's) is served, each folder a root of its own. Files can be read,
 * written, created, renamed and deleted there.
 */
public class StorageProvider extends DocumentsProvider {
    private static final String ROOT_ID = "xdroid360";

    private static final String[] ROOT_COLUMNS = {
            Root.COLUMN_ROOT_ID, Root.COLUMN_MIME_TYPES, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
            Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_AVAILABLE_BYTES };
    private static final String[] DOCUMENT_COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE };

    static String authority(Context context) {
        return context.getPackageName() + ".storage";
    }

    /** Opens a folder of the launcher's (an instance's, say) in a file manager. */
    static void open(Context context, File folder) {
        Uri uri = DocumentsContract.buildDocumentUri(authority(context), folder.getAbsolutePath());
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, Document.MIME_TYPE_DIR)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(Intent.createChooser(view, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(context, R.string.instance_storage_none, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** The phone's external files folder: the first root. */
    private File base() {
        Context c = getContext();
        File external = c.getExternalFilesDir(null);
        return external != null ? external : c.getFilesDir();
    }

    /** Every root: the phone's folder, then each mounted SD card's folder for this app. */
    private java.util.List<File> bases() {
        java.util.List<File> out = new java.util.ArrayList<>();
        out.add(base());
        File[] dirs = getContext().getExternalFilesDirs(null);
        for (int i = 1; dirs != null && i < dirs.length; i++) {
            if (dirs[i] != null && android.os.Environment.MEDIA_MOUNTED.equals(
                    android.os.Environment.getExternalStorageState(dirs[i]))) out.add(dirs[i]);
        }
        return out;
    }

    private boolean isBase(File f) {
        for (File b : bases()) if (b.equals(f)) return true;
        return false;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    // ---------------------------------------------------------------- paths

    /** The file for a document id, only inside the base folder (no "..", no links out of it). */
    private File fileFor(String documentId) throws FileNotFoundException {
        File f = new File(documentId);
        try {
            String path = f.getCanonicalPath();
            boolean inside = false;
            for (File b : bases()) {
                String base = b.getCanonicalPath();
                inside |= path.equals(base) || path.startsWith(base + File.separator);
            }
            if (!inside) throw new FileNotFoundException("outside the launcher's storage: " + documentId);
        } catch (IOException e) {
            throw new FileNotFoundException(e.toString());
        }
        if (!f.exists()) throw new FileNotFoundException("no " + documentId);
        return f;
    }

    private static String mimeOf(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (type != null) return type;
        }
        return "application/octet-stream";
    }

    private void addRow(MatrixCursor cursor, File f) {
        int flags = 0;
        if (f.isDirectory()) {
            if (f.canWrite()) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        } else if (f.canWrite()) {
            flags |= Document.FLAG_SUPPORTS_WRITE;
        }
        File parent = f.getParentFile();
        if (parent != null && parent.canWrite() && !isBase(f)) {
            flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        }
        String mime = mimeOf(f);
        if (mime.startsWith("image/")) flags |= Document.FLAG_SUPPORTS_THUMBNAIL;
        cursor.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, f.getAbsolutePath())
                .add(Document.COLUMN_DISPLAY_NAME, isBase(f) ? getContext().getString(R.string.app_name) : f.getName())
                .add(Document.COLUMN_SIZE, f.isDirectory() ? null : f.length())
                .add(Document.COLUMN_MIME_TYPE, mime)
                .add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
                .add(Document.COLUMN_FLAGS, flags);
    }

    // ---------------------------------------------------------------- queries

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : ROOT_COLUMNS);
        java.util.List<File> bases = bases();
        for (int i = 0; i < bases.size(); i++) {
            File base = bases.get(i);
            result.newRow()
                    .add(Root.COLUMN_ROOT_ID, i == 0 ? ROOT_ID : ROOT_ID + "-sd" + i)
                    .add(Root.COLUMN_DOCUMENT_ID, base.getAbsolutePath())
                    .add(Root.COLUMN_SUMMARY, i == 0 ? null : getContext().getString(R.string.build_storage_sd))
                    .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD)
                    .add(Root.COLUMN_TITLE, getContext().getString(R.string.app_name))
                    .add(Root.COLUMN_MIME_TYPES, "*/*")
                    .add(Root.COLUMN_AVAILABLE_BYTES, base.getFreeSpace())
                    .add(Root.COLUMN_ICON, R.mipmap.ic_launcher);
        }
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        addRow(result, fileFor(documentId));
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        File[] children = fileFor(parentDocumentId).listFiles();
        if (children != null) for (File f : children) addRow(result, f);
        return result;
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        return documentId.startsWith(parentDocumentId.endsWith(File.separator)
                ? parentDocumentId : parentDocumentId + File.separator);
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        return mimeOf(fileFor(documentId));
    }

    // ---------------------------------------------------------------- reading and writing

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        return ParcelFileDescriptor.open(fileFor(documentId), ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    public android.content.res.AssetFileDescriptor openDocumentThumbnail(String documentId,
            android.graphics.Point sizeHint, CancellationSignal signal) throws FileNotFoundException {
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(fileFor(documentId), ParcelFileDescriptor.MODE_READ_ONLY);
        return new android.content.res.AssetFileDescriptor(pfd, 0, android.content.res.AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        File parent = fileFor(parentDocumentId);
        File f = freeName(parent, displayName);
        try {
            boolean made = Document.MIME_TYPE_DIR.equals(mimeType) ? f.mkdir() : f.createNewFile();
            if (!made) throw new FileNotFoundException("can't create " + f);
        } catch (IOException e) {
            throw new FileNotFoundException(e.toString());
        }
        return f.getAbsolutePath();
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        File f = fileFor(documentId);
        File to = freeName(f.getParentFile(), displayName);
        if (!f.renameTo(to)) throw new FileNotFoundException("can't rename " + f);
        return to.getAbsolutePath();
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        File f = fileFor(documentId);
        if (isBase(f)) throw new FileNotFoundException("the launcher's own folder isn't deleted");
        if (!deleteTree(f)) throw new FileNotFoundException("can't delete " + f);
    }

    @Override
    public void removeDocument(String documentId, String parentDocumentId) throws FileNotFoundException {
        deleteDocument(documentId);
    }

    /** name in dir, or "name (2)", "name (3)"... if that's taken; never a path out of dir. */
    private static File freeName(File dir, String name) throws FileNotFoundException {
        if (name == null || name.isEmpty() || name.contains("/") || name.equals(".") || name.equals("..")) {
            throw new FileNotFoundException("bad name " + name);
        }
        File f = new File(dir, name);
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int n = 2; f.exists(); n++) f = new File(dir, stem + " (" + n + ")" + ext);
        return f;
    }

    private static boolean deleteTree(File f) {
        if (f.isDirectory() && !isLink(f)) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) if (!deleteTree(c)) return false;
        }
        return f.delete();
    }

    private static boolean isLink(File f) {
        return java.nio.file.Files.isSymbolicLink(f.toPath());
    }
}
