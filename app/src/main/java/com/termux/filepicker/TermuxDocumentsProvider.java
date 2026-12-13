package com.termux.filepicker;

import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import com.termux.R;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A document provider for the Storage Access Framework which exposes the files in the
 * $HOME/ directory to other apps.
 * <p/>
 * Note that this replaces providing an activity matching the ACTION_GET_CONTENT intent:
 * <p/>
 * "A document provider and ACTION_GET_CONTENT should be considered mutually exclusive. If you
 * support both of them simultaneously, your app will appear twice in the system picker UI,
 * offering two different ways of accessing your stored data. This would be confusing for users."
 * - http://developer.android.com/guide/topics/providers/document-provider.html#43
 */
public class TermuxDocumentsProvider extends DocumentsProvider {

    private static final String ALL_MIME_TYPES = "*/*";

    private static final File BASE_DIR = TermuxConstants.TERMUX_FILES_DIR;


    // The default columns to return information about a root if no specific
    // columns are requested in a query.
    private static final String[] DEFAULT_ROOT_PROJECTION = new String[]{
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_MIME_TYPES,
        Root.COLUMN_FLAGS,
        Root.COLUMN_ICON,
        Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY,
        Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_AVAILABLE_BYTES
    };

    // The default columns to return information about a document if no specific
    // columns are requested in a query.
    private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[]{
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE
    };

    static boolean isCanonicalUnder(String rootCanon, String targetCanon) {
        if (rootCanon == null || targetCanon == null) {
            return false;
        }
        if (targetCanon.equals(rootCanon)) {
            return true;
        }
        String prefix = rootCanon.endsWith("/") ? rootCanon : (rootCanon + "/");
        return targetCanon.startsWith(prefix);
    }

    static boolean isChildDocumentUnderBase(File baseDir, String parentDocumentId, String documentId) {
        if (baseDir == null || parentDocumentId == null || documentId == null
            || parentDocumentId.isEmpty() || documentId.isEmpty()) {
            return false;
        }
        try {
            String baseCanon = baseDir.getCanonicalPath();
            String parentCanon = new File(parentDocumentId).getCanonicalPath();
            String childCanon = new File(documentId).getCanonicalPath();
            if (!isCanonicalUnder(baseCanon, parentCanon) || !isCanonicalUnder(baseCanon, childCanon)) {
                return false;
            }
            return isCanonicalUnder(parentCanon, childCanon);
        } catch (IOException e) {
            return false;
        }
    }

    static File resolveScopedFile(File baseDir, String docId, boolean requireExists) throws FileNotFoundException {
        if (docId == null || docId.isEmpty()) {
            throw new FileNotFoundException("Invalid document id");
        }
        final File f = new File(docId);
        try {
            String baseCanon = baseDir.getCanonicalPath();
            String targetCanon = f.getCanonicalPath();
            if (!isCanonicalUnder(baseCanon, targetCanon)) {
                throw new FileNotFoundException("Access denied outside app files directory");
            }
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to resolve document path");
        }
        if (requireExists && !f.exists()) {
            throw new FileNotFoundException(f.getAbsolutePath() + " not found");
        }
        return f;
    }

    private static void validateDisplayName(String displayName) throws FileNotFoundException {
        if (displayName == null) {
            throw new FileNotFoundException("Invalid display name");
        }
        String trimmed = displayName.trim();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed)
            || ".".equals(displayName) || "..".equals(displayName)) {
            throw new FileNotFoundException("Invalid display name: " + displayName);
        }
        for (int i = 0; i < displayName.length(); i++) {
            char c = displayName.charAt(i);
            if (c == '/' || c == '\\' || c == '\0') {
                throw new FileNotFoundException("Display name must not contain path separators");
            }
        }
    }

    static File createScopedChild(File baseDir, String parentDocumentId, String mimeType, String displayName)
        throws FileNotFoundException {
        validateDisplayName(displayName);
        File parent = resolveScopedFile(baseDir, parentDocumentId, true);
        if (!parent.isDirectory()) {
            throw new FileNotFoundException("Parent document is not a directory");
        }
        final String baseCanon;
        final String parentCanon;
        try {
            baseCanon = baseDir.getCanonicalPath();
            parentCanon = parent.getCanonicalPath();
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to resolve parent directory");
        }

        File newFile = new File(parent, displayName);
        int noConflictId = 2;
        while (newFile.exists()) {
            newFile = new File(parent, displayName + " (" + noConflictId++ + ")");
        }
        try {
            String newCanon = newFile.getCanonicalPath();
            if (newCanon.equals(parentCanon) || !isCanonicalUnder(parentCanon, newCanon)
                || !isCanonicalUnder(baseCanon, newCanon)) {
                throw new FileNotFoundException("Refusing to create document outside parent directory");
            }
            boolean succeeded;
            if (Document.MIME_TYPE_DIR.equals(mimeType)) {
                succeeded = newFile.mkdir();
            } else {
                succeeded = newFile.createNewFile();
            }
            if (!succeeded) {
                throw new FileNotFoundException("Failed to create document with id " + newFile.getPath());
            }
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to create document with id " + newFile.getPath());
        }
        return newFile;
    }

    static List<File> collectScopedChildren(File baseDir, File parent) {
        File[] children = parent.listFiles();
        if (children == null || children.length == 0) {
            return Collections.emptyList();
        }
        final String baseCanon;
        try {
            baseCanon = baseDir.getCanonicalPath();
        } catch (IOException e) {
            return Collections.emptyList();
        }
        List<File> out = new ArrayList<>(children.length);
        for (File child : children) {
            if (!child.exists()) {
                continue;
            }
            try {
                if (isCanonicalUnder(baseCanon, child.getCanonicalPath())) {
                    out.add(child);
                }
            } catch (IOException ignored) {
            }
        }
        return out;
    }

    static List<File> searchScopedFiles(File baseDir, File root, String query, int maxResults) {
        if (maxResults <= 0) {
            return Collections.emptyList();
        }
        final String baseCanon;
        final String rootCanon;
        try {
            baseCanon = baseDir.getCanonicalPath();
            rootCanon = root.getCanonicalPath();
        } catch (IOException e) {
            return Collections.emptyList();
        }
        if (!isCanonicalUnder(baseCanon, rootCanon)) {
            return Collections.emptyList();
        }

        final String queryLower = (query != null) ? query.toLowerCase(Locale.ROOT) : "";
        final List<File> matches = new ArrayList<>();
        final LinkedList<File> pending = new LinkedList<>();
        final Set<String> visitedDirs = new HashSet<>();
        pending.add(root);

        while (!pending.isEmpty() && matches.size() < maxResults) {
            final File file = pending.removeFirst();
            if (!file.exists()) {
                continue;
            }
            final String fileCanon;
            try {
                fileCanon = file.getCanonicalPath();
            } catch (IOException e) {
                continue;
            }
            if (!isCanonicalUnder(baseCanon, fileCanon) || !isCanonicalUnder(rootCanon, fileCanon)) {
                continue;
            }
            if (file.isDirectory()) {
                if (!visitedDirs.add(fileCanon)) {
                    continue;
                }
                File[] children = file.listFiles();
                if (children != null) {
                    Collections.addAll(pending, children);
                }
            } else if (file.getName().toLowerCase(Locale.ROOT).contains(queryLower)) {
                matches.add(file);
            }
        }
        return matches;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_ROOT_PROJECTION);
        BASE_DIR.mkdirs();

        final MatrixCursor.RowBuilder row = result.newRow();
        row.add(Root.COLUMN_ROOT_ID, getDocIdForFile(BASE_DIR));
        row.add(Root.COLUMN_DOCUMENT_ID, getDocIdForFile(BASE_DIR));
        row.add(Root.COLUMN_SUMMARY, "containers & home");
        row.add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_SEARCH | Root.FLAG_SUPPORTS_IS_CHILD);
        row.add(Root.COLUMN_TITLE, TermuxConstants.TERMUX_APP_NAME);
        row.add(Root.COLUMN_MIME_TYPES, ALL_MIME_TYPES);
        row.add(Root.COLUMN_AVAILABLE_BYTES, BASE_DIR.getFreeSpace());
        row.add(Root.COLUMN_ICON, R.mipmap.ic_launcher);
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        includeFile(result, documentId, null);
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder) throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        final File parent = getFileForDocId(parentDocumentId);
        for (File file : collectScopedChildren(BASE_DIR, parent)) {
            includeFile(result, null, file);
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openDocument(final String documentId, String mode, CancellationSignal signal) throws FileNotFoundException {
        final File file = getFileForDocId(documentId);
        final int accessMode = ParcelFileDescriptor.parseMode(mode);
        return ParcelFileDescriptor.open(file, accessMode);
    }

    @Override
    public AssetFileDescriptor openDocumentThumbnail(String documentId, Point sizeHint, CancellationSignal signal) throws FileNotFoundException {
        final File file = getFileForDocId(documentId);
        final ParcelFileDescriptor pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        return new AssetFileDescriptor(pfd, 0, file.length());
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName) throws FileNotFoundException {
        File newFile = createScopedChild(BASE_DIR, parentDocumentId, mimeType, displayName);
        return getDocIdForFile(newFile);
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        File file = getFileForDocId(documentId);
        try {
            if (file.getCanonicalPath().equals(BASE_DIR.getCanonicalPath())) {
                throw new FileNotFoundException("Cannot delete root directory");
            }
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            throw new FileNotFoundException("Failed to resolve document id " + documentId);
        }
        if (!file.delete()) {
            throw new FileNotFoundException("Failed to delete document with id " + documentId);
        }
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        File file = getFileForDocId(documentId);
        return getMimeType(file);
    }

    @Override
    public Cursor querySearchDocuments(String rootId, String query, String[] projection) throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        final File parent = getFileForDocId(rootId);
        final int maxSearchResults = 50;
        for (File match : searchScopedFiles(BASE_DIR, parent, query, maxSearchResults)) {
            includeFile(result, null, match);
        }
        return result;
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        return isChildDocumentUnderBase(BASE_DIR, parentDocumentId, documentId);
    }

    /**
     * Get the document id given a file. This document id must be consistent across time as other
     * applications may save the ID and use it to reference documents later.
     */
    private static String getDocIdForFile(File file) {
        return file.getAbsolutePath();
    }

    /**
     * Get the file given a document id (the reverse of {@link #getDocIdForFile(File)}).
     */
    private static File getFileForDocId(String docId) throws FileNotFoundException {
        return resolveScopedFile(BASE_DIR, docId, true);
    }

    private static String getMimeType(File file) {
        if (file.isDirectory()) {
            return Document.MIME_TYPE_DIR;
        } else {
            final String name = file.getName();
            final int lastDot = name.lastIndexOf('.');
            if (lastDot >= 0) {
                final String extension = name.substring(lastDot + 1).toLowerCase(Locale.ROOT);
                final String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                if (mime != null) return mime;
            }
            return "application/octet-stream";
        }
    }

    /**
     * Add a representation of a file to a cursor.
     *
     * @param result the cursor to modify
     * @param docId  the document ID representing the desired file (may be null if given file)
     * @param file   the File object representing the desired file (may be null if given docID)
     */
    private void includeFile(MatrixCursor result, String docId, File file)
        throws FileNotFoundException {
        if (docId == null) {
            docId = getDocIdForFile(file);
        } else {
            file = getFileForDocId(docId);
        }

        int flags = 0;
        if (file.isDirectory()) {
            if (file.canWrite()) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        } else if (file.canWrite()) {
            flags |= Document.FLAG_SUPPORTS_WRITE;
        }
        boolean isRoot = false;
        try {
            isRoot = file.getCanonicalPath().equals(BASE_DIR.getCanonicalPath());
        } catch (IOException ignored) {
        }
        File parentFile = file.getParentFile();
        if (!isRoot && parentFile != null && parentFile.canWrite()) {
            flags |= Document.FLAG_SUPPORTS_DELETE;
        }

        final String displayName = file.getName();
        final String mimeType = getMimeType(file);
        if (mimeType.startsWith("image/")) flags |= Document.FLAG_SUPPORTS_THUMBNAIL;

        final MatrixCursor.RowBuilder row = result.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, docId);
        row.add(Document.COLUMN_DISPLAY_NAME, displayName);
        row.add(Document.COLUMN_SIZE, file.length());
        row.add(Document.COLUMN_MIME_TYPE, mimeType);
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
        row.add(Document.COLUMN_FLAGS, flags);
        row.add(Document.COLUMN_ICON, R.mipmap.ic_launcher);
    }

}
