/*
 * Copyright (c) 2022 2bllw8
 * SPDX-License-Identifier: GPL-3.0-only
 */
package exe.bbllw8.anemo.documents.provider;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsProvider;
import android.provider.MediaStore;
import android.system.Int64Ref;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.Log;
import android.webkit.MimeTypeMap;

import androidx.annotation.CallSuper;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A helper class for {@link android.provider.DocumentsProvider} to perform file operations on local
 * files.
 * <p>
 * Based on {@code com.android.internal.content.FileSystemProvider}.
 */
@SuppressLint("ExifInterface")
@SuppressWarnings("UnusedReturnValue")
public abstract class FileSystemProvider extends DocumentsProvider {
    private static final String TAG = "FileSystemProvider";

    private static final int DEFAULT_SEARCH_RESULT_LIMIT = 23;
    private static final int MAX_SEARCH_RESULT_LIMIT = 1000;

    /**
     * Time to wait before cleaning up an abandoned asynchronous cursor from the cache. This
     * protects against memory leaks if the caller never retrieves the result.
     */
    private static final long ASYNC_CURSOR_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(1);

    /**
     * Optional boolean included in a directory {@link Cursor#getExtras()} to initiate an
     * asynchronous query.
     */
    private static final String QUERY_ARG_USE_ASYNC = "android:query-arg-use-async";

    /**
     * Optional int included in a directory {@link Cursor#getExtras()} providing a sequence number
     * for re-queries.
     */
    private static final String QUERY_ARG_REQUERY_SEQUENCE = "android:query-arg-requery-sequence";

    private String[] defaultProjection;

    @GuardedBy("observers")
    private final ArrayMap<Path, DirectoryObserver> observers = new ArrayMap<>();

    /**
     * Stores populated cursors keyed by their sequence number.
     */
    private final ConcurrentHashMap<Integer, Cursor> sequenceCache = new ConcurrentHashMap<>();

    /**
     * Generator for unique sequence numbers.
     */
    private final AtomicInteger sequenceGenerator = new AtomicInteger(0);

    /**
     * Throttles concurrent background listings to bound system resource usage.
     */
    protected ExecutorService fetchExecutor;

    private Handler handler;

    protected ContentResolver cr;


    /**
     * Checks if the calling app has the MANAGE_DOCUMENTS permission.
     */
    protected boolean callingAppHasManageDocumentsPermissions() {
        final Context context = getContext();
        return context != null
                && context.checkCallingOrSelfPermission(Manifest.permission.MANAGE_DOCUMENTS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private int getNextAsyncSequenceNumber() {
        return sequenceGenerator.updateAndGet(val -> val == Integer.MAX_VALUE ? 1 : val + 1);
    }

    private boolean isNotAsyncLoadingAllowed() {
        return !callingAppHasManageDocumentsPermissions();
    }


    /**
     * Checks if a request should be handled asynchronously.
     */
    private boolean isNotAsyncLoadingRequest(@Nullable Bundle queryArgs) {
        return isNotAsyncLoadingAllowed()
                || queryArgs == null
                || !queryArgs.getBoolean(QUERY_ARG_USE_ASYNC);
    }

    /**
     * Retrieves and removes a cached cursor for a valid sequence number.
     */
    @Nullable
    private Cursor checkAsyncResultCache(@Nullable Bundle queryArgs) {
        if (isNotAsyncLoadingAllowed()
                || queryArgs == null
                || !queryArgs.containsKey(QUERY_ARG_REQUERY_SEQUENCE)) {
            return null;
        }

        final int sequence = queryArgs.getInt(QUERY_ARG_REQUERY_SEQUENCE);
        Cursor cached = sequenceCache.remove(sequence);
        if (cached != null) {
            // We use the cursor instance as the token to ensure strict reference equality.
            // MessageQueue relies on ==, which would fail with autoboxed integers.
            handler.removeCallbacksAndMessages(cached);
        } else {
            Log.e(TAG, "Cache miss for async sequence: " + sequence);
        }
        return cached;
    }

    /**
     * Adds a populated cursor to the sequence cache and schedules a background cleanup task. If the
     * cursor is not retrieved (which removes it from the cache) within {@link
     * #ASYNC_CURSOR_TIMEOUT_MS}, the cleanup task will automatically remove and close it. If the
     * Cursor is removed, subsequent requests for that sequence will fall back to performing another
     * asynchronous loading task.
     *
     * @param sequence The unique sequence number identifying the asynchronous request.
     * @param cursor   The populated cursor to be cached.
     */
    private void addToCacheAndScheduleCleanup(int sequence, Cursor cursor) {
        sequenceCache.put(sequence, cursor);
        // We use the Cursor instance as the identity token. Because MessageQueue relies on
        // reference equality (==) for cancellation, using the unique Cursor object avoids the
        // identity bugs caused by autoboxed integer sequences.
        if (Build.VERSION.SDK_INT >= 28) {
            handler.postDelayed(() -> executeCleanup(sequence), cursor, ASYNC_CURSOR_TIMEOUT_MS);
        } else {
            handler.postDelayed(() -> executeCleanup(sequence), ASYNC_CURSOR_TIMEOUT_MS);
        }
    }

    private void executeCleanup(int sequence) {
        // Cache removal and cursor closing occur on the fetch executor to avoid blocking the main
        // thread with potential file system I/O.
        try {
            fetchExecutor.execute(() -> {
                Cursor abandoned = sequenceCache.remove(sequence);
                if (abandoned != null) {
                    Log.w(TAG, "Cleaning up abandoned async cursor for sequence: " + sequence);
                    abandoned.close();
                }
            });
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "Cleanup task rejected (provider likely shut down): " + e.getMessage());
        }
    }

    /**
     * Returns an empty loading cursor with a sequence number for re-queries. We use a {@link
     * LoadingCursor} here (which is a plain {@link MatrixCursor}) instead of a {@link
     * DirectoryCursor} to avoid unwanted notifications from the underlying file system during the
     * initial load, which could trigger redundant synchronous loads.
     */
    private @NonNull LoadingCursor createLoadingCursor(@NonNull String[] projection, int sequence) {
        final LoadingCursor result = new LoadingCursor(resolveProjection(projection));

        final Bundle extras = new Bundle();
        extras.putBoolean(DocumentsContract.EXTRA_LOADING, true);
        extras.putInt(QUERY_ARG_REQUERY_SEQUENCE, sequence);
        result.setExtras(extras);
        return result;
    }

    protected abstract Uri buildNotificationUri(String docId);

    /**
     * Callback indicating that the given document has been modified. This gives
     * the provider a hook to invalidate cached data, such as {@code sdcardfs}.
     */
    @SuppressWarnings("unused")
    protected void onDocIdChanged(String docId) {
        // Default is no-op
    }

    /**
     * Callback indicating that the given document has been deleted or moved. This gives
     * the provider a hook to revoke the uri permissions.
     */
    @SuppressWarnings("unused")
    protected void onDocIdDeleted(String docId, boolean shouldRevokeUriPermission) {
        // Default is no-op
    }

    /**
     * Whether the given path is essential for the provider functionality
     * (e.g., root path).
     */
    protected boolean isNotEssential(Path path) {
        return true;
    }

    @Override
    public boolean onCreate() {
        throw new UnsupportedOperationException(
                "Subclass should override this and call onCreate(defaultDocumentProjection)"
        );
    }

    @CallSuper
    protected void onCreate(String[] defaultProjection) {
        this.defaultProjection = defaultProjection;
        handler = new Handler(Objects.requireNonNull(Looper.myLooper()));
        cr = Objects.requireNonNull(getContext()).getContentResolver();
        if (fetchExecutor == null) {
            final ThreadPoolExecutor executor =
                    new ThreadPoolExecutor(
                            /* corePoolSize= */ 4,
                            /* maximumPoolSize= */ 4,
                            /* keepAliveTime= */ 60L,
                            TimeUnit.SECONDS,
                            new LinkedBlockingQueue<>());
            executor.allowCoreThreadTimeOut(true);
            fetchExecutor = executor;
        }
    }

    @Override
    public void shutdown() {
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        synchronized (observers) {
            for (DirectoryObserver observer : observers.values()) {
                observer.stopWatching();
            }
            observers.clear();
        }
        for (Cursor cursor : sequenceCache.values()) {
            cursor.close();
        }
        sequenceCache.clear();
        if (fetchExecutor != null) {
            fetchExecutor.shutdownNow();
        }
        super.shutdown();
    }

    @Override
    public boolean isChildDocument(String parentDocId, String docId) {
        try {
            final Path parent = getPathForId(parentDocId).toAbsolutePath();
            final Path doc = getPathForId(docId).toAbsolutePath();
            return contains(parent, doc);
        } catch (IOException e) {
            throw new IllegalArgumentException(
                    "Failed to determine if " + docId + " is child of " + parentDocId + ": " + e
            );
        }
    }

    private static boolean contains(@Nullable Path dir, @Nullable Path file) {
        if (dir == null || file == null) {
            return false;
        }
        final String filePath = file.toAbsolutePath().toString();
        String dirPath = dir.toAbsolutePath().toString();
        if (dirPath.equals(filePath)) {
            return true;
        }
        if (!dirPath.endsWith("/")) {
            dirPath += "/";
        }
        return filePath.startsWith(dirPath);
    }

    @Nullable
    @Override
    public Bundle getDocumentMetadata(@NonNull String documentId)
            throws FileNotFoundException {
        if (Build.VERSION.SDK_INT < 29) {
            return null;
        }
        final Path path = getPathForId(documentId);
        if (!Files.isReadable(path)) {
            return null;
        }
        if (!Document.MIME_TYPE_DIR.equals(getDocumentType(documentId))) {
            return null;
        }

        final Int64Ref treeCount = new Int64Ref(0);
        final Int64Ref treeSize = new Int64Ref(0);
        try {
            Files.walkFileTree(path, new FileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    treeCount.value += 1;
                    treeSize.value += attrs.size();
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            Log.e(TAG, "An error occurred retrieving the metadata", e);
            return null;
        }

        final Bundle res = new Bundle();
        res.putLong(DocumentsContract.METADATA_TREE_COUNT, treeCount.value);
        res.putLong(DocumentsContract.METADATA_TREE_SIZE, treeSize.value);
        return res;
    }

    @Override
    public String createDocument(String docId,
                                 String mimeType,
                                 String displayName) throws FileNotFoundException {
        final Path parent = getPathForId(docId);
        if (!Files.isDirectory(parent)) {
            throw new IllegalArgumentException("Not a folder: " + docId);
        }

        final Path path = PathUtils.buildUniquePath(parent, mimeType, displayName);
        final String childId;
        if (Document.MIME_TYPE_DIR.equals(mimeType)) {
            try {
                childId = getDocIdForPath(Files.createDirectory(path));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            onDocIdChanged(childId);
        } else {
            try {
                childId = getDocIdForPath(Files.createFile(path));
                onDocIdChanged(childId);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to touch " + path + ": " + e);
            }
        }
        updateMediaStore(Objects.requireNonNull(getContext()), path);
        return childId;
    }

    @Override
    public String renameDocument(String documentId,
                                 String displayName) throws FileNotFoundException {
        // Since this provider treats renames as generating a completely new
        // docId, we're okay with letting the MIME type change.
        final String docName = PathUtils.buildValidFileName(displayName);
        final Path before = getPathForId(documentId);
        final Path after = PathUtils.buildUniquePath(before.getParent(), docName);
        try {
            Files.move(before, after);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        final String afterDocId = getDocIdForPath(after);
        onDocIdChanged(documentId);
        onDocIdChanged(afterDocId);
        final Context context = Objects.requireNonNull(getContext());
        updateMediaStore(context, before);
        updateMediaStore(context, after);
        if (!TextUtils.equals(documentId, afterDocId)) {
            // DocumentsProvider handles the revoking / granting uri permission for the docId and
            // the afterDocId in the renameDocument case. Don't need to call revokeUriPermission
            // for the docId here.
            onDocIdDeleted(documentId, /* shouldRevokeUriPermission */ false);
            return afterDocId;
        } else {
            // Same ID, return null according to specs.
            return null;
        }
    }

    @Override
    public String moveDocument(String sourceDocumentId,
                               String sourceParentDocumentId,
                               String targetParentDocumentId) throws FileNotFoundException {
        final Path before = getPathForId(sourceDocumentId);
        final Path parent = getPathForId(targetParentDocumentId);
        final String documentName = before.getFileName().toString();
        final Path after = parent.resolve(documentName);
        try {
            Files.move(before, after);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        final String docId = getDocIdForPath(after);
        onDocIdChanged(sourceDocumentId);
        onDocIdDeleted(sourceDocumentId, /* shouldRevokeUriPermission */ true);
        onDocIdChanged(docId);
        // update the database
        final Context context = Objects.requireNonNull(getContext());
        updateMediaStore(context, before);
        updateMediaStore(getContext(), after);
        return docId;
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        final Path path = getPathForId(documentId);
        try {
            if (Files.isDirectory(path)) {
                PathUtils.deleteContents(path);
            } else {
                // We could be deleting pending media which doesn't have any content yet,
                // so only throw if the file exists, and we fail to delete it.
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        onDocIdChanged(documentId);
        onDocIdDeleted(documentId, /* shouldRevokeUriPermission */ true);
        final Context context = Objects.requireNonNull(getContext());
        updateMediaStore(context, path);
    }

    @Override
    public Cursor queryDocument(String documentId,
                                String[] projection) throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(resolveProjection(projection));
        includePath(result, documentId, null);
        return result;
    }

    /**
     * WARNING: this method should really be {@code final}, but for the backward compatibility it's
     * not; new classes that extend {@link FileSystemProvider} should override
     * {@link #queryChildDocuments(String, String[])}, not this method.
     */
    @Override
    public Cursor queryChildDocuments(String documentId,
                                      String[] projection,
                                      String sortOrder) throws FileNotFoundException {
        return queryChildDocuments(documentId, projection);
    }

    /**
     * This method is similar to {@link #queryChildDocuments(String, String[], String)}, however, it
     * enables the use of {@link Bundle} arguments to initiate asynchronous loading.
     */
    @Override
    public Cursor queryChildDocuments(String parentDocumentId,
                                      String[] projection,
                                      Bundle queryArgs) throws FileNotFoundException {
        // If the caller is the system document manager and provides a re-query sequence number that
        // is already cached, exit early and return that value.
        final Cursor cached = checkAsyncResultCache(queryArgs);
        if (cached != null) {
            return cached;
        }

        // If no valid sequence number was supplied, check if the caller has requested an
        // asynchronous query; otherwise, fall through to the synchronous flow.
        if (isNotAsyncLoadingRequest(queryArgs)) {
            return super.queryChildDocuments(parentDocumentId, projection, queryArgs);
        }

        final Path parent = getPathForId(parentDocumentId);
        if (!Files.isDirectory(parent)) {
            Log.w(TAG, '"' + parentDocumentId + "\" is not a directory");
            return new DirectoryCursor(resolveProjection(projection), parentDocumentId, parent);
        }

        final int sequence = getNextAsyncSequenceNumber();
        final String[] columns = resolveProjection(projection);
        final String docId = parentDocumentId;
        final LoadingCursor loadingCursor = createLoadingCursor(columns, sequence);

        final Future<?> job = fetchExecutor.submit(() -> startDirectoryLoader(
                parent,
                columns,
                /* includeHidden= */
                sequence,
                loadingCursor,
                docId
        ));
        loadingCursor.setJob(job);

        return loadingCursor;
    }

    protected Cursor queryChildDocuments(String documentId,
                                         String[] projection) throws FileNotFoundException {
        final Path parent = getPathForId(documentId);
        final MatrixCursor result = new DirectoryCursor(
                resolveProjection(projection), documentId, parent);

        if (!Files.isDirectory(parent)) {
            Log.w(TAG, '"' + documentId + "\" is not a directory");
            return result;
        }

        try (final Stream<Path> children = Files.list(parent)) {
            //noinspection SimplifyStreamApiCallChains
            for (final Path child : children.collect(Collectors.toList())) {
                includePath(result, null, child);
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to list content of \"" + documentId + "\"");
        }
        return result;
    }

    /**
     * Populates a single pending cursor on a background thread to keep the caller responsive during
     * long listings.
     */
    private void startDirectoryLoader(
            Path parent,
            String[] projection,
            int sequence,
            LoadingCursor loadingCursor,
            String docId) {
        final DirectoryCursor result = new DirectoryCursor(projection, docId, parent);
        // Note: Files.newDirectoryStream() blocks on underlying native file system I/O,
        // which may not respond to thread interruption immediately. Cancellation relies
        // on cooperative checks (Thread.isInterrupted()) during iteration.
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(parent)) {
            for (Path entry : stream) {
                if (Thread.currentThread().isInterrupted()) {
                    result.close();
                    return;
                }
                includePath(result, /* docId= */ null, entry);
            }
        } catch (Exception e) {
            final Bundle extras = new Bundle();
            // TODO(b/419879340): Use a user-readable error string instead of the raw message.
            extras.putString(DocumentsContract.EXTRA_ERROR, e.getMessage());
            result.setExtras(extras);
            Log.e(TAG, "Failed to load directory", e);
        }

        addToCacheAndScheduleCleanup(sequence, result);
        loadingCursor.notifyChanged();
    }

    @Override
    public Cursor querySearchDocuments(@NonNull String docId,
                                       String[] projection,
                                       @NonNull Bundle queryArgs)
            throws FileNotFoundException {
        return querySearchDocuments(getPathForId(docId), projection, Set.of(), queryArgs);
    }

    /**
     * Searches documents under the given folder.
     * <p>
     * To avoid runtime explosion only returns the at most 23 items unless the caller
     * (DocumentsUI) explicitly asks for up to MAX_SEARCH_RESULT_LIMIT using a non-negative limit.
     *
     * @param folder     the root folder where recursive search begins
     * @param projection projection of the returned cursor
     * @param exclusion  absolute file paths to exclude from result
     * @param queryArgs  the query arguments for search
     * @return cursor containing search result. Include
     * {@link ContentResolver#EXTRA_HONORED_ARGS} in {@link Cursor}
     * extras {@link Bundle} when any QUERY_ARG_* value was honored
     * during the preparation of the results.
     * @throws FileNotFoundException when root folder doesn't exist or search fails
     * @see ContentResolver#EXTRA_HONORED_ARGS
     */
    public final Cursor querySearchDocuments(Path folder,
                                             String[] projection,
                                             Set<String> exclusion,
                                             Bundle queryArgs) throws FileNotFoundException {
        // If the caller is the system document manager and provides a re-query sequence number that
        // is already cached, exit early and return that value.
        final Cursor cached = checkAsyncResultCache(queryArgs);
        if (cached != null) {
            return cached;
        }

        // If no valid sequence number was supplied, check if the caller has requested an
        // asynchronous query; otherwise, fall through to the synchronous flow.
        if (isNotAsyncLoadingRequest(queryArgs)) {
            return querySearchDocumentsSync(folder, projection, exclusion, queryArgs);
        }

        final int sequence = getNextAsyncSequenceNumber();
        final String[] columns = resolveProjection(projection);
        final LoadingCursor loadingCursor = createLoadingCursor(columns, sequence);

        final Future<?> job = fetchExecutor.submit(() -> startSearchLoader(
                folder,
                exclusion,
                queryArgs,
                columns,
                sequence,
                loadingCursor
        ));
        loadingCursor.setJob(job);

        return loadingCursor;
    }

    private Cursor querySearchDocumentsSync(Path folder,
                                            String[] projection,
                                            Set<String> exclusion,
                                            Bundle queryArgs) throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(resolveProjection(projection));
        int maxResults = queryArgs.getInt(ContentResolver.QUERY_ARG_LIMIT, DEFAULT_SEARCH_RESULT_LIMIT);
        if (maxResults > MAX_SEARCH_RESULT_LIMIT) {
            maxResults = MAX_SEARCH_RESULT_LIMIT;
        } else if (maxResults < 0) {
            maxResults = DEFAULT_SEARCH_RESULT_LIMIT;
        }

        // We'll be a running a BFS here.
        final Queue<Path> pending = new ArrayDeque<>();
        for (Path child : PathUtils.listPathsOrEmpty(folder)) {
            pending.offer(child);
        }

        while (!pending.isEmpty() && result.getCount() < maxResults) {
            if (Thread.currentThread().isInterrupted()) {
                return result;
            }
            final Path path = pending.poll();
            if (Files.isDirectory(path)) {
                for (final Path child : PathUtils.listPathsOrEmpty(path)) {
                    pending.offer(child);
                }
            }

            if (path != null && exclusion.contains(path.toAbsolutePath().toString())) {
                continue;
            }

            if (matchSearchQueryArguments(path, queryArgs)) {
                includePath(result, null, path);
            }
        }

        final String[] handledQueryArgs = getHandledQueryArguments(queryArgs);
        if (handledQueryArgs.length > 0) {
            final Bundle extras = new Bundle();
            extras.putStringArray(ContentResolver.EXTRA_HONORED_ARGS, handledQueryArgs);
            result.setExtras(extras);
        }
        return result;
    }

    private void startSearchLoader(
            Path folder,
            Set<String> exclusion,
            Bundle queryArgs,
            String[] projection,
            int sequence,
            LoadingCursor loadingCursor) {
        try {
            final Cursor result = querySearchDocumentsSync(
                    folder,
                    projection,
                    exclusion,
                    queryArgs
            );
            if (Thread.currentThread().isInterrupted()) {
                if (result != null) {
                    result.close();
                }
                return;
            }
            addToCacheAndScheduleCleanup(sequence, result);
            loadingCursor.notifyChanged();
        } catch (Exception e) {
            final MatrixCursor errorResult = new MatrixCursor(resolveProjection(projection));
            final Bundle extras = new Bundle();
            // TODO(b/419879340): Use a user-readable error string instead of the raw message.
            extras.putString(DocumentsContract.EXTRA_ERROR, e.getMessage());
            errorResult.setExtras(extras);
            addToCacheAndScheduleCleanup(sequence, errorResult);
            Log.e(TAG, "Failed to load search results", e);
            loadingCursor.notifyChanged();
        }
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        return getDocumentType(documentId, getPathForId(documentId));
    }

    private String getDocumentType(final String documentId, final Path path) {
        if (Files.isDirectory(path)) {
            return Document.MIME_TYPE_DIR;
        } else {
            final int lastDot = documentId.lastIndexOf('.');
            if (lastDot >= 0) {
                final String extension = documentId.substring(lastDot + 1).toLowerCase();
                final String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                if (mime != null) {
                    return mime;
                }
            }
            return "application/octet-stream";
        }
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId,
                                             String mode,
                                             CancellationSignal signal)
            throws FileNotFoundException {
        final Path path = getPathForId(documentId);

        final int pfdMode = ParcelFileDescriptor.parseMode(mode);
        if (path == null) {
            throw new FileNotFoundException("Failed to open " + documentId);
        } else if (pfdMode == ParcelFileDescriptor.MODE_READ_ONLY) {
            return openFileForRead(path);
        } else {
            try {
                // When finished writing, kick off media scanner
                return ParcelFileDescriptor.open(
                        path.toFile(),
                        pfdMode,
                        handler,
                        (IOException ignored) -> {
                            onDocIdChanged(documentId);
                            scanPath(path);
                        }
                );
            } catch (IOException e) {
                throw new FileNotFoundException("Failed to open for writing: " + e);
            }
        }
    }

    private ParcelFileDescriptor openFileForRead(final Path target) throws FileNotFoundException {
        if (Build.VERSION.SDK_INT < 31) {
            return openFileForReadFallbackMode(target);
        }

        final Bundle scanResult = cr.call(
                "media",
                "scan_file",
                target.toAbsolutePath().toString(),
                null
        );
        if (scanResult == null) {
            return openFileForReadFallbackMode(target);
        }
        //noinspection deprecation
        final Uri uri = Build.VERSION.SDK_INT >= 33
                ? scanResult.getParcelable(Intent.EXTRA_STREAM, Uri.class)
                : scanResult.getParcelable(Intent.EXTRA_STREAM);
        if (uri == null) {
            Log.w(TAG, "Failed to retrieve media store URI for: " + target);
            return openFileForReadFallbackMode(target);
        }

        // Passing the calling uid via EXTRA_MEDIA_CAPABILITIES_UID, so that the decision to
        // transcode or not transcode can be made based upon the calling app's uid, and not based
        // upon the Provider's uid.
        final Bundle opts = new Bundle();
        opts.putInt(MediaStore.EXTRA_MEDIA_CAPABILITIES_UID, Binder.getCallingUid());

        // We don't want to close the FD we give back
        //noinspection resource
        final AssetFileDescriptor afd = cr.openTypedAssetFileDescriptor(uri, "*/*", opts);
        if (afd == null) {
            Log.w(TAG, "Failed to open with media_capabilities uid for URI: " + uri);
            return openFileForReadFallbackMode(target);
        }

        return afd.getParcelFileDescriptor();
    }

    private ParcelFileDescriptor openFileForReadFallbackMode(Path target) throws FileNotFoundException {
        return ParcelFileDescriptor.open(target.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /**
     * Test if the file matches the query arguments.
     *
     * @param path      the file to test
     * @param queryArgs the query arguments
     */
    private boolean matchSearchQueryArguments(@Nullable Path path, Bundle queryArgs) {
        if (path == null) {
            return false;
        }

        final String fileMimeType;
        final String fileName = path.getFileName().toString();

        if (Files.isDirectory(path)) {
            fileMimeType = DocumentsContract.Document.MIME_TYPE_DIR;
        } else {
            int dotPos = fileName.lastIndexOf('.');
            if (dotPos < 0) {
                return false;
            }
            final String extension = fileName.substring(dotPos + 1);
            fileMimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        }
        long lastModifiedTime = 0L;
        try {
            lastModifiedTime = Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
        }
        long size = 0L;
        try {
            size = Files.size(path);
        } catch (IOException ignored) {
        }
        return matchSearchQueryArguments(
                queryArgs, fileName, fileMimeType, lastModifiedTime, size);
    }

    @SuppressWarnings({
            "RedundantSuppression",
            "deprecation",
    })
    private static void updateMediaStore(@NonNull Context context, Path path) {
        final Intent intent;
        // For file, check whether the file name is .nomedia or not.
        // If yes, scan the parent directory to update all files in the directory.
        if (!Files.isDirectory(path) && path.getFileName().toString().endsWith("nomedia")) {
            intent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE,
                    Uri.fromFile(path.getParent().toFile()));
        } else {
            intent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(path.toFile()));
        }
        context.sendBroadcast(intent);
    }

    protected final boolean matchSearchQueryArguments(Bundle queryArgs,
                                                      String displayName,
                                                      String mimeType,
                                                      long lastModified,
                                                      long size) {
        if (queryArgs == null) {
            return true;
        }

        final boolean hasSdk29 = Build.VERSION.SDK_INT >= 29;

        final String argDisplayName = hasSdk29
                ? queryArgs.getString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, "")
                : "";
        if (!argDisplayName.isEmpty()) {
            if (!displayName.toLowerCase().contains(argDisplayName.toLowerCase())) {
                return false;
            }
        }

        final long argFileSize = hasSdk29
                ? queryArgs.getLong(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, -1)
                : -1;
        if (argFileSize != -1 && size < argFileSize) {
            return false;
        }

        final long argLastModified = hasSdk29
                ? queryArgs.getLong(DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER, -1)
                : -1;
        if (argLastModified != -1 && lastModified < argLastModified) {
            return false;
        }

        final String[] argMimeTypes = hasSdk29
                ? queryArgs.getStringArray(DocumentsContract.QUERY_ARG_MIME_TYPES)
                : null;
        if (argMimeTypes != null && argMimeTypes.length > 0) {
            mimeType = Intent.normalizeMimeType(mimeType);
            for (String type : argMimeTypes) {
                if (mimeTypeMatches(mimeType, Intent.normalizeMimeType(type))) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    protected final String[] getHandledQueryArguments(Bundle queryArgs) {
        if (queryArgs == null) {
            return new String[0];
        }

        final ArrayList<String> args = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            if (queryArgs.keySet().contains(DocumentsContract.QUERY_ARG_EXCLUDE_MEDIA)) {
                args.add(DocumentsContract.QUERY_ARG_EXCLUDE_MEDIA);
            }
            if (queryArgs.keySet().contains(DocumentsContract.QUERY_ARG_DISPLAY_NAME)) {
                args.add(DocumentsContract.QUERY_ARG_DISPLAY_NAME);
            }
            if (queryArgs.keySet().contains(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER)) {
                args.add(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER);
            }
            if (queryArgs.keySet().contains(DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER)) {
                args.add(DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER);
            }
            if (queryArgs.keySet().contains(DocumentsContract.QUERY_ARG_MIME_TYPES)) {
                args.add(DocumentsContract.QUERY_ARG_MIME_TYPES);
            }
        }

        if (queryArgs.keySet().contains(ContentResolver.QUERY_ARG_LIMIT)) {
            args.add(ContentResolver.QUERY_ARG_LIMIT);
        }
        return args.toArray(new String[0]);
    }

    @SuppressWarnings("deprecation")
    private void scanPath(Path path) {
        final Intent intent = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
        intent.setData(Uri.fromFile(path.toFile()));
        Objects.requireNonNull(getContext()).sendBroadcast(intent);
    }

    @Override
    public AssetFileDescriptor openDocumentThumbnail(
            String documentId, Point sizeHint, CancellationSignal signal)
            throws FileNotFoundException {
        final Path path = getPathForId(documentId);
        return openImageThumbnail(path);
    }

    protected final AssetFileDescriptor openImageThumbnail(Path path) throws FileNotFoundException {
        final ParcelFileDescriptor pfd = ParcelFileDescriptor.open(
                path.toFile(),
                ParcelFileDescriptor.MODE_READ_ONLY
        );
        try {
            final ExifInterface exif = new ExifInterface(path.toAbsolutePath().toString());

            final long[] thumb = exif.getThumbnailRange();
            if (thumb != null) {
                // If we use thumb to decode, we need to handle the rotation by ourselves.
                Bundle extras = null;
                switch (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1)) {
                    case ExifInterface.ORIENTATION_ROTATE_90:
                        extras = new Bundle(1);
                        extras.putInt(DocumentsContract.EXTRA_ORIENTATION, 90);
                        break;
                    case ExifInterface.ORIENTATION_ROTATE_180:
                        extras = new Bundle(1);
                        extras.putInt(DocumentsContract.EXTRA_ORIENTATION, 180);
                        break;
                    case ExifInterface.ORIENTATION_ROTATE_270:
                        extras = new Bundle(1);
                        extras.putInt(DocumentsContract.EXTRA_ORIENTATION, 270);
                        break;
                }

                return new AssetFileDescriptor(pfd, thumb[0], thumb[1], extras);
            }
        } catch (IOException ignored) {
        }

        // Do full file decoding, we don't need to handle the orientation
        return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH, null);
    }

    protected MatrixCursor.RowBuilder includePath(final MatrixCursor result,
                                                  String docId,
                                                  Path path) throws FileNotFoundException {
        final String[] columns = result.getColumnNames();
        final MatrixCursor.RowBuilder row = result.newRow();

        if (docId == null) {
            docId = getDocIdForPath(path);
        } else {
            path = getPathForId(docId);
        }

        final String mimeType = getDocumentType(docId, path);
        row.add(Document.COLUMN_DOCUMENT_ID, docId);
        row.add(Document.COLUMN_MIME_TYPE, mimeType);

        final int flagIndex = indexOf(columns, Document.COLUMN_FLAGS);
        if (flagIndex != -1) {
            final boolean isDir = mimeType.equals(Document.MIME_TYPE_DIR);
            int flags = 0;
            if (Files.isWritable(path)) {
                if (isNotEssential(path)) {
                    flags |= Document.FLAG_SUPPORTS_DELETE;
                }
                flags |= Document.FLAG_SUPPORTS_RENAME;
                flags |= Document.FLAG_SUPPORTS_MOVE;

                if (isDir) {
                    flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
                } else {
                    flags |= Document.FLAG_SUPPORTS_WRITE;
                }
            }

            if (isDir && shouldBlockDirectoryFromTree(docId) && Build.VERSION.SDK_INT >= 30) {
                flags |= Document.FLAG_DIR_BLOCKS_OPEN_DOCUMENT_TREE;
            }

            if (mimeType.startsWith("image/")) {
                flags |= Document.FLAG_SUPPORTS_THUMBNAIL;
            }

            if (typeSupportsMetadata(mimeType) && Build.VERSION.SDK_INT >= 29) {
                flags |= Document.FLAG_SUPPORTS_METADATA;
            }
            row.add(Document.COLUMN_FLAGS, flags);
        }

        final int displayNameIndex = indexOf(columns, Document.COLUMN_DISPLAY_NAME);
        if (displayNameIndex != -1) {
            row.add(Document.COLUMN_DISPLAY_NAME, path.getFileName().toString());
        }

        final int lastModifiedIndex = indexOf(columns, Document.COLUMN_LAST_MODIFIED);
        if (lastModifiedIndex != -1) {
            long lastModified = 0L;
            try {
                lastModified = Files.getLastModifiedTime(path).toMillis();
            } catch (IOException ignored) {
            }
            // Only publish dates reasonably after epoch
            if (lastModified > 31536000000L) {
                row.add(Document.COLUMN_LAST_MODIFIED, lastModified);
            }
        }
        final int sizeIndex = indexOf(columns, Document.COLUMN_SIZE);
        if (sizeIndex != -1) {
            try {
                row.add(Document.COLUMN_SIZE, Files.size(path));
            } catch (IOException ignored) {
            }
        }

        // Return the row builder just in case any subclass want to add more stuff to it.
        return row;
    }

    /**
     * @return if the directory that should be blocked from being selected when the user launches
     * an {@link Intent#ACTION_OPEN_DOCUMENT_TREE} intent.
     * @see Document#FLAG_DIR_BLOCKS_OPEN_DOCUMENT_TREE
     */
    @SuppressWarnings({"unused", "RedundantThrows"})
    protected boolean shouldBlockDirectoryFromTree(@NonNull String documentId)
            throws FileNotFoundException {
        return false;
    }

    protected boolean typeSupportsMetadata(String mimeType) {
        return "image/jpg".equals(mimeType)
                || "image/jpeg".equals(mimeType)
                || Document.MIME_TYPE_DIR.equals(mimeType);
    }

    protected abstract Path getPathForId(String docId) throws FileNotFoundException;

    protected abstract String getDocIdForPath(Path path);

    private String[] resolveProjection(String[] projection) {
        return projection == null ? defaultProjection : projection;
    }

    private void startObserving(Path path, Uri notifyUri, DirectoryCursor cursor) {
        synchronized (observers) {
            DirectoryObserver observer = observers.get(path);
            if (observer == null) {
                observer = Build.VERSION.SDK_INT >= 29
                        ? new DirectoryObserver(path, cr, notifyUri)
                        : new DirectoryObserver(path.toFile().getAbsolutePath(), cr, notifyUri);
                observer.startWatching();
                observers.put(path, observer);
            }
            observer.cursors.add(cursor);
        }
    }

    private void stopObserving(Path path, DirectoryCursor cursor) {
        synchronized (observers) {
            final DirectoryObserver observer = observers.get(path);
            if (observer == null) {
                return;
            }

            observer.cursors.remove(cursor);
            if (observer.cursors.isEmpty()) {
                observers.remove(path);
                observer.stopWatching();
            }
        }
    }

    /**
     * A {@link MatrixCursor} that can be manually notified of changes. We use this instead of
     * {@link DirectoryCursor} for initial loading to avoid unwanted notifications from the
     * underlying file system, which could trigger redundant synchronous loads.
     */
    private static class LoadingCursor extends MatrixCursor {
        private @Nullable Future<?> mJob;

        LoadingCursor(String[] columnNames) {
            super(columnNames);
        }

        /**
         * Assigns the background job responsible for population. If the cursor is already closed,
         * the job is cancelled immediately.
         */
        public void setJob(@Nullable Future<?> job) {
            synchronized (this) {
                if (isClosed() && job != null) {
                    job.cancel(true);
                } else {
                    mJob = job;
                }
            }
        }

        /**
         * Exposes the protected {@link #onChange(boolean)} method to allow background loaders to
         * signal that the cached result is ready.
         */
        public void notifyChanged() {
            onChange(false);
        }

        @Override
        public void close() {
            synchronized (this) {
                if (mJob != null && !mJob.isDone()) {
                    Log.w(TAG, "Cancelling async loading while in progress");
                    mJob.cancel(true);
                }
            }
            super.close();
        }
    }

    public static boolean mimeTypeMatches(String mimeType, String filter) {
        if (mimeType == null) {
            return false;
        }

        final String[] mimeTypeParts = mimeType.split("/");
        final String[] filterParts = filter.split("/");

        if (filterParts.length != 2) {
            throw new IllegalArgumentException(
                    "Ill-formatted MIME type filter. Must be type/subtype");
        }
        if (filterParts[0].isEmpty() || filterParts[1].isEmpty()) {
            throw new IllegalArgumentException(
                    "Ill-formatted MIME type filter. Type or subtype empty");
        }
        if (mimeTypeParts.length != 2) {
            return false;
        }
        if (!"*".equals(filterParts[0]) && !filterParts[0].equals(mimeTypeParts[0])) {
            return false;
        }
        return "*".equals(filterParts[1]) || filterParts[1].equals(mimeTypeParts[1]);
    }

    private static <T> int indexOf(T[] array, T target) {
        if (array == null) {
            return -1;
        }
        for (int i = 0; i < array.length; i++) {
            if (Objects.equals(array[i], target)) {
                return i;
            }
        }
        return -1;
    }

    private static String joinNewline(String... args) {
        return TextUtils.join("\n", args);
    }

    private class DirectoryCursor extends MatrixCursor {
        private final Path path;

        public DirectoryCursor(String[] columnNames, String docId, Path path) {
            super(columnNames);
            this.path = path;

            final Uri notifyUri = buildNotificationUri(docId);
            if (Build.VERSION.SDK_INT >= 29) {
                setNotificationUris(cr, Collections.singletonList(notifyUri));
            } else {
                setNotificationUri(cr, notifyUri);
            }

            startObserving(path, notifyUri, this);
        }

        public void notifyChanged() {
            onChange(false);
        }

        @Override
        public void close() {
            super.close();
            stopObserving(path, this);
        }
    }

    private static class DirectoryObserver extends FileObserver {
        private static final int NOTIFY_EVENTS = ATTRIB | CLOSE_WRITE | MOVED_FROM | MOVED_TO
                | CREATE | DELETE | DELETE_SELF | MOVE_SELF;

        private final Path path;
        private final ContentResolver resolver;
        private final Uri notifyUri;
        private final CopyOnWriteArrayList<DirectoryCursor> cursors;

        @SuppressWarnings({
                "RedundantSuppression",
                "deprecation",
        })
        public DirectoryObserver(String absolutePath, ContentResolver resolver, Uri notifyUri) {
            super(absolutePath, NOTIFY_EVENTS);
            this.path = Paths.get(absolutePath);
            this.resolver = resolver;
            this.notifyUri = notifyUri;
            this.cursors = new CopyOnWriteArrayList<>();
        }

        @RequiresApi(29)
        public DirectoryObserver(Path path, ContentResolver resolver, Uri notifyUri) {
            super(path.toFile(), NOTIFY_EVENTS);
            this.path = path;
            this.resolver = resolver;
            this.notifyUri = notifyUri;
            this.cursors = new CopyOnWriteArrayList<>();
        }

        @Override
        public void onEvent(int event, String path) {
            if ((event & NOTIFY_EVENTS) != 0) {
                for (DirectoryCursor cursor : cursors) {
                    cursor.notifyChanged();
                }
                resolver.notifyChange(notifyUri, null, 0);
            }
        }

        @NonNull
        @Override
        public String toString() {
            final String filePath = path.toAbsolutePath().toString();
            return "DirectoryObserver{file=" + filePath + ", ref=" + cursors.size() + "}";
        }
    }
}
