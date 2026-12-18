package io.github.otakukisaragishintaro.boundlesschatdiscord.core;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import androidx.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 有容量上限的双层翻译缓存。
 *
 * 缓存键由原文精确内容与完整翻译配置版本共同计算 SHA-256 得到。
 * 译文表只保存哈希键和译文；统计表只保存聚合计数及最近命中时间。
 * 数据库不保存原文、API 密钥或额外请求头。
 *
 * 数据库位于 Discord 的应用私有目录，可跨进程重启、重新登录和设备重启保留；
 * 清除 Discord 应用数据或卸载应用会删除缓存。
 */
public final class TranslationCache {
    private static final int MEMORY_ENTRIES = 512;
    private static final int DEFAULT_DISK_ENTRIES = 100000;
    private static final String DATABASE_NAME = "boundless_translation_cache.db";
    private static final String TABLE = "translations";
    private static final String STATS_TABLE = "cache_statistics";
    private static final int DIAGNOSTIC_QUEUE_CAPACITY = 256;
    private static final AtomicLong DROPPED_DIAGNOSTIC_LOGS = new AtomicLong();

    private static volatile Context sContext;
    @Nullable private static volatile String sModulePackageName;
    private static volatile TranslationCache sInstance;

    /** 安装翻译 Hook 前，使用目标应用 Context 初始化数据库存储位置。 */
    public static void initialize(@Nullable Context context, @Nullable String modulePackageName) {
        if (context == null) return;
        sContext = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        sModulePackageName = modulePackageName;
    }

    /**
     * Forward an enabled Discord-process diagnostic event to the module app's private log store.
     * The existing single worker serializes IPC writes and keeps provider calls off UI/render threads.
     */
    public static void publishDiagnosticLog(int priority, String tag, String message) {
        publishDiagnosticLog(priority, tag, message, ProjectLog.currentRequestId());
    }

    public static void publishDiagnosticLog(int priority, String tag, String message,
                                             @Nullable String requestId) {
        TranslationCache cache = sInstance;
        Context context = sContext;
        String modulePackageName = sModulePackageName;
        if (cache == null || context == null || modulePackageName == null
                || modulePackageName.isEmpty()) return;
        try {
            cache.countPublisher.execute(new DiagnosticLogTask(
                    context, modulePackageName, priority, tag,
                    message == null ? "" : message, requestId));
        } catch (Throwable failure) {
            android.util.Log.w("BoundlessChatDiscord",
                    "diagnostic log IPC scheduling failed errorClass="
                            + failure.getClass().getSimpleName());
        }
    }

    /**
     * Publish only the persistent entry count to the module app. The ContentProvider call is
     * dispatched on a dedicated worker so a cache write never blocks Discord's main thread.
     */
    public void publishEntryCountToModule(int count) {
        if (count < 0) return;
        try {
            countPublisher.execute(() -> {
                Context context = sContext;
                String modulePackageName = sModulePackageName;
                if (context == null || modulePackageName == null || modulePackageName.isEmpty()) {
                    ProjectLog.warnOnce("cache.count.publish.context_missing",
                            "local translation cache count publish skipped reason=module_endpoint_unavailable");
                    return;
                }
                try {
                    boolean published = CacheCountProvider.publish(context, modulePackageName, count);
                    if (published) {
                        ProjectLog.info("local translation cache count published count=" + count);
                    } else {
                        ProjectLog.warnOnce("cache.count.publish.rejected",
                                "local translation cache count publish failed reason=provider_rejected");
                    }
                } catch (Throwable failure) {
                    String message = failure.getMessage();
                    if (message == null || message.isEmpty()) message = "none";
                    message = message.replace('\n', ' ').replace('\r', ' ');
                    if (message.length() > 180) message = message.substring(0, 180);
                    ProjectLog.warnOnce("cache.count.publish.failed",
                            "local translation cache count publish failed errorClass="
                                    + failure.getClass().getSimpleName()
                                    + " errorMessage=" + message);
                }
            });
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.count.publish.schedule_failed",
                    "local translation cache count publish scheduling failed errorClass="
                            + failure.getClass().getSimpleName());
        }
    }

    /** Publish aggregate statistics through the UID-checked module provider. */
    public void publishStatisticsToModule(CacheStatistics statistics) {
        if (statistics == null) return;
        Context context = sContext;
        String modulePackageName = sModulePackageName;
        if (context == null || modulePackageName == null || modulePackageName.isEmpty()) {
            ProjectLog.warnOnce("cache.stats.publish.context_missing",
                    "local translation cache statistics publish skipped reason=module_endpoint_unavailable");
            return;
        }
        try {
            boolean published = CacheCountProvider.publishStatistics(context, modulePackageName,
                    statistics.hits, statistics.misses, statistics.lastHitAt);
            if (!published) {
                ProjectLog.warnOnce("cache.stats.publish.rejected",
                        "local translation cache statistics publish failed reason=provider_rejected");
            }
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.stats.publish.failed",
                    "local translation cache statistics publish failed errorClass="
                            + failure.getClass().getSimpleName());
        }
    }

    public static TranslationCache get() {
        TranslationCache cache = sInstance;
        if (cache == null) {
            synchronized (TranslationCache.class) {
                cache = sInstance;
                if (cache == null) {
                    cache = new TranslationCache(MEMORY_ENTRIES);
                    sInstance = cache;
                }
            }
        }
        return cache;
    }

    /**
     * LSPosed 热重载时只释放进程内对象，不删除 SQLite 数据库，
     * 让下一代运行时继续复用已经保存的译文。
     */
    public static void reset() {
        synchronized (TranslationCache.class) {
            TranslationCache old = sInstance;
            sInstance = null;
            if (old != null) {
                old.flushStatistics();
                old.closeStatisticsScheduler();
                old.closeDatabase();
                old.closeCountPublisher();
            }
        }
    }

    private final int maxMemoryEntries;
    private final ThreadPoolExecutor countPublisher;
    private final ScheduledExecutorService statisticsScheduler;
    private volatile int maxDiskEntries = DEFAULT_DISK_ENTRIES;
    private int writesSincePrune;
    /** -1 means not loaded yet; after initialization this tracks SQLite rows incrementally. */
    private int diskEntryCount = -1;
    @Nullable private volatile java.util.function.IntConsumer countListener;
    @Nullable private volatile java.util.function.Consumer<CacheStatistics> statisticsListener;
    private long pendingHits;
    private long pendingMisses;
    private long pendingLastHitAt;
    private boolean statisticsFlushScheduled;
    private final LinkedHashMap<String, String> memory;
    private DatabaseHelper helper;
    private SQLiteDatabase database;

    TranslationCache(int maxEntries) {
        maxMemoryEntries = Math.max(1, maxEntries);
        statisticsScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "BoundlessChat-CacheStats");
            thread.setDaemon(true);
            return thread;
        });
        countPublisher = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingDeque<>(DIAGNOSTIC_QUEUE_CAPACITY), runnable -> {
                    Thread thread = new Thread(runnable, "BoundlessChat-CacheCount");
                    thread.setDaemon(true);
                    return thread;
                }, (rejected, executor) -> {
                    if (executor.isShutdown()) {
                        throw new RejectedExecutionException("Cache publisher is shut down");
                    }
                    if (rejected instanceof DiagnosticLogTask
                            && ((DiagnosticLogTask) rejected).priority >= android.util.Log.WARN) {
                        // Keep warnings/errors ahead of queued informational diagnostics.
                        for (Runnable queued : executor.getQueue()) {
                            if (queued instanceof DiagnosticLogTask
                                    && ((DiagnosticLogTask) queued).priority < android.util.Log.WARN
                                    && executor.getQueue().remove(queued)) {
                                DROPPED_DIAGNOSTIC_LOGS.incrementAndGet();
                                break;
                            }
                        }
                    }
                    if (executor.getQueue().offer(rejected)) return;
                    if (rejected instanceof DiagnosticLogTask) {
                        DROPPED_DIAGNOSTIC_LOGS.incrementAndGet();
                        return;
                    }
                    throw new RejectedExecutionException("Cache publisher queue is full");
                });
        memory = new LinkedHashMap<String, String>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > TranslationCache.this.maxMemoryEntries;
            }
        };
    }

    /** 先查询内存 LRU；未命中时再查询 SQLite 持久化缓存。 */
    @Nullable
    public synchronized String get(String key) {
        if (key == null || key.isEmpty()) return null;
        String cached = memory.get(key);
        if (cached != null) {
            recordCacheHit();
            return cached;
        }

        SQLiteDatabase db = database();
        if (db == null) return null;
        Cursor cursor = null;
        try {
            cursor = db.query(TABLE, new String[]{"translated"},
                    "cache_key=?", new String[]{key}, null, null, null, "1");
            if (!cursor.moveToFirst()) {
                recordCacheMiss();
                return null;
            }
            cached = cursor.getString(0);
            if (cached == null || cached.isEmpty()) {
                recordCacheMiss();
                return null;
            }
            ContentValues touch = new ContentValues();
            touch.put("last_access", System.currentTimeMillis());
            db.update(TABLE, touch, "cache_key=?", new String[]{key});
            memory.put(key, cached);
            recordCacheHit();
            return cached;
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.read.failed",
                    "local translation cache read failed errorClass="
                            + failure.getClass().getSimpleName());
            // A damaged/unavailable cache must never prevent a normal API translation.
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    /** A successful cache lookup is one hit, regardless of whether it came from memory or SQLite. */
    private void recordCacheHit() {
        // Pure in-memory unit-test instances have no Discord database and must not start
        // background workers or emit diagnostics into unrelated test log captures.
        if (sContext == null) return;
        pendingHits++;
        pendingLastHitAt = System.currentTimeMillis();
        scheduleStatisticsFlush();
    }

    /** Only a completed SQLite lookup that found no usable translation is a valid miss. */
    private void recordCacheMiss() {
        if (sContext == null) return;
        pendingMisses++;
        scheduleStatisticsFlush();
    }

    private void scheduleStatisticsFlush() {
        if (statisticsFlushScheduled) return;
        statisticsFlushScheduled = true;
        try {
            statisticsScheduler.schedule(this::flushStatistics, 200L, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException rejected) {
            statisticsFlushScheduled = false;
            ProjectLog.warnOnce("cache.stats.flush.schedule_failed",
                    "local translation cache statistics flush scheduling failed reason=publisher_rejected");
        }
    }

    /** Merge pending counters in the background; the synchronized cache lock serializes reset. */
    private void flushStatistics() {
        CacheStatistics snapshot = null;
        synchronized (this) {
            try {
                if (pendingHits == 0L && pendingMisses == 0L) return;
                SQLiteDatabase db = database();
                if (db == null) return;
                long hits = pendingHits;
                long misses = pendingMisses;
                long lastHitAt = pendingLastHitAt;
                db.execSQL("UPDATE " + STATS_TABLE
                                + " SET hits=hits+?, misses=misses+?, "
                                + "last_hit_at=MAX(last_hit_at, ?) WHERE id=1",
                        new Object[]{hits, misses, lastHitAt});
                pendingHits = 0L;
                pendingMisses = 0L;
                pendingLastHitAt = 0L;
                snapshot = readStatistics(db);
            } catch (Throwable failure) {
                ProjectLog.warnOnce("cache.stats.flush.failed",
                        "local translation cache statistics flush failed errorClass="
                                + failure.getClass().getSimpleName());
            } finally {
                statisticsFlushScheduled = false;
            }
        }
        // Provider IPC is deliberately outside the cache lock so lookups never wait on Binder.
        publishStatistics(snapshot);
    }

    /** Persistent totals plus the current not-yet-flushed batch. Returns null on storage errors. */
    @Nullable
    public synchronized CacheStatistics getStatistics() {
        SQLiteDatabase db = database();
        if (db == null) return null;
        Cursor cursor = null;
        try {
            cursor = db.rawQuery("SELECT hits, misses, last_hit_at FROM "
                    + STATS_TABLE + " WHERE id=1", null);
            if (!cursor.moveToFirst()) return null;
            return new CacheStatistics(
                    cursor.getLong(0) + pendingHits,
                    cursor.getLong(1) + pendingMisses,
                    Math.max(cursor.getLong(2), pendingLastHitAt));
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.stats.read.failed",
                    "local translation cache statistics read failed errorClass="
                            + failure.getClass().getSimpleName());
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    /** Attach the statistics publisher and publish the persisted snapshot off the render thread. */
    public synchronized void setStatisticsListener(
            @Nullable java.util.function.Consumer<CacheStatistics> listener) {
        statisticsListener = listener;
        if (listener == null) return;
        try {
            statisticsScheduler.execute(() -> {
                CacheStatistics snapshot;
                synchronized (TranslationCache.this) {
                    SQLiteDatabase db = database();
                    snapshot = db == null ? null : readStatistics(db);
                }
                publishStatistics(snapshot);
            });
        } catch (RejectedExecutionException rejected) {
            ProjectLog.warnOnce("cache.stats.publish.schedule_failed",
                    "local translation cache statistics publish scheduling failed reason=publisher_rejected");
        }
    }

    private void publishStatistics(@Nullable CacheStatistics statistics) {
        java.util.function.Consumer<CacheStatistics> listener = statisticsListener;
        if (listener == null || statistics == null) return;
        try {
            listener.accept(statistics);
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.stats.publish.failed",
                    "local translation cache statistics publish failed errorClass="
                            + failure.getClass().getSimpleName());
        }
    }

    @Nullable
    private CacheStatistics readStatistics(SQLiteDatabase db) {
        Cursor cursor = null;
        try {
            cursor = db.rawQuery("SELECT hits, misses, last_hit_at FROM "
                    + STATS_TABLE + " WHERE id=1", null);
            if (!cursor.moveToFirst()) return null;
            return new CacheStatistics(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2));
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.stats.read.failed",
                    "local translation cache statistics read failed errorClass="
                            + failure.getClass().getSimpleName());
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    /** Reset counters only; translation rows and the memory LRU remain untouched. */
    public synchronized boolean resetStatistics() {
        SQLiteDatabase db = database();
        if (db == null) return false;
        try {
            db.beginTransaction();
            try {
                db.execSQL("UPDATE " + STATS_TABLE
                        + " SET hits=0, misses=0, last_hit_at=0 WHERE id=1");
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            pendingHits = 0L;
            pendingMisses = 0L;
            pendingLastHitAt = 0L;
            try {
                statisticsScheduler.execute(() -> {
                    CacheStatistics snapshot;
                    synchronized (TranslationCache.this) {
                        SQLiteDatabase current = database();
                        snapshot = current == null ? null : readStatistics(current);
                    }
                    publishStatistics(snapshot);
                });
            } catch (RejectedExecutionException rejected) {
                ProjectLog.warnOnce("cache.stats.reset.publish_failed",
                        "local translation cache reset statistics publish scheduling failed");
            }
            return true;
        } catch (Throwable failure) {
            ProjectLog.warn("local translation cache statistics reset failed errorClass="
                    + failure.getClass().getSimpleName());
            return false;
        }
    }

    /** Immutable, privacy-safe aggregate statistics; no cache keys or message content are exposed. */
    public static final class CacheStatistics {
        public final long hits;
        public final long misses;
        public final long lastHitAt;

        CacheStatistics(long hits, long misses, long lastHitAt) {
            this.hits = Math.max(0L, hits);
            this.misses = Math.max(0L, misses);
            this.lastHitAt = Math.max(0L, lastHitAt);
        }

        public double getHitRatePercent() {
            double total = (double) hits + (double) misses;
            return total == 0.0d ? 0.0d : (hits * 100.0d) / total;
        }

        public long getApiRequestsSaved() {
            return hits;
        }
    }

    /** 修改持久化 LRU 容量；仅淘汰超出新上限的最久未使用条目。 */
    public synchronized void setMaxDiskEntries(int maxEntries) {
        int bounded = Math.max(1, Math.min(maxEntries, 1000000));
        maxDiskEntries = bounded;
        SQLiteDatabase db = database();
        if (db != null) {
            prune(db);
            refreshEntryCount(db);
            publishEntryCount();
        }
    }

    /** 设置跨进程缓存数量监听；仅发布计数，不暴露原文或译文。 */
    public synchronized void setCountListener(@Nullable java.util.function.IntConsumer listener) {
        countListener = listener;
        if (listener != null) {
            try {
                listener.accept(getEntryCount());
                ProjectLog.info("local translation cache count listener initialized");
            } catch (Throwable failure) {
                ProjectLog.warn("local translation cache count listener failed errorClass="
                        + failure.getClass().getSimpleName());
            }
        }
    }

    /** 返回持久化译文条目数，供设置页展示。 */
    public synchronized int getEntryCount() {
        SQLiteDatabase db = database();
        if (db == null) return 0;
        if (diskEntryCount < 0) {
            refreshEntryCount(db);
        }
        return Math.max(0, diskEntryCount);
    }

    /** Only run the aggregate query when the count is first loaded or after an LRU prune. */
    private void refreshEntryCount(SQLiteDatabase db) {
        Cursor cursor = null;
        try {
            cursor = db.rawQuery("SELECT COUNT(*) FROM " + TABLE, null);
            if (cursor.moveToFirst()) {
                diskEntryCount = Math.max(0, cursor.getInt(0));
            }
        } catch (Throwable ignored) {
            // Keep the last known value; a later refresh can recover from a transient failure.
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private void publishEntryCount() {
        java.util.function.IntConsumer listener = countListener;
        if (listener != null) {
            try { listener.accept(getEntryCount()); } catch (Throwable ignored) { }
        }
    }

    private void prune(SQLiteDatabase db) {
        try {
            db.execSQL("DELETE FROM " + TABLE
                    + " WHERE cache_key NOT IN (SELECT cache_key FROM " + TABLE
                    + " ORDER BY last_access DESC LIMIT " + maxDiskEntries + ")");
        } catch (Throwable failure) {
            ProjectLog.warnOnce("cache.prune.failed",
                    "local translation cache prune failed errorClass="
                            + failure.getClass().getSimpleName());
            // Capacity maintenance must not interrupt translation.
        }
    }

    /** 只保存成功且非空的译文。 */
    public synchronized void put(String key, String translated) {
        if (key == null || key.isEmpty() || translated == null || translated.isEmpty()) return;
        memory.put(key, translated);

        SQLiteDatabase db = database();
        if (db == null) {
            ProjectLog.warnOnce("cache.write.database_unavailable",
                    "local translation cache write skipped reason=database_unavailable");
            return;
        }
        try {
            // REPLACE also updates existing rows. Distinguish inserts so the visible count
            // advances only for a genuinely new persisted translation.
            Cursor existing = null;
            boolean alreadyStored;
            try {
                existing = db.query(TABLE, new String[]{"cache_key"},
                        "cache_key=?", new String[]{key}, null, null, null, "1");
                alreadyStored = existing.moveToFirst();
            } finally {
                if (existing != null) existing.close();
            }

            ContentValues values = new ContentValues();
            values.put("cache_key", key);
            values.put("translated", translated);
            values.put("last_access", System.currentTimeMillis());
            long rowId = db.insertWithOnConflict(
                    TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE);
            if (rowId == -1L) {
                ProjectLog.warn("local translation cache write failed reason=sqlite_insert_rejected");
                return;
            }

            if (!alreadyStored && diskEntryCount >= 0) {
                diskEntryCount++;
            }

            // Batch LRU maintenance to avoid a full-table prune on every insert at 1M entries.
            boolean pruned = ++writesSincePrune >= 32;
            if (pruned) {
                writesSincePrune = 0;
                prune(db);
                refreshEntryCount(db);
            }

            // New rows change the count; a prune can also change it even when this key existed.
            if (!alreadyStored || pruned) {
                publishEntryCount();
            }
            ProjectLog.info("local translation cache write status=STORED newEntry="
                    + !alreadyStored + " entryCount=" + getEntryCount());
        } catch (Throwable failure) {
            ProjectLog.warn("local translation cache write failed errorClass="
                    + failure.getClass().getSimpleName());
            // Memory cache remains useful even when persistent storage is unavailable.
        }
    }

    public synchronized void remove(String key) {
        if (key == null) return;
        memory.remove(key);
        SQLiteDatabase db = database();
        if (db != null) {
            try {
                int deleted = db.delete(TABLE, "cache_key=?", new String[]{key});
                if (deleted > 0) {
                    if (diskEntryCount >= 0) {
                        diskEntryCount = Math.max(0, diskEntryCount - deleted);
                    }
                    publishEntryCount();
                }
            } catch (Throwable ignored) {
                // Cache invalidation failure must not break message rendering.
            }
        }
    }

    /** 用户明确请求时才完整清空；普通配置变化不会调用此方法。 */
    public synchronized void clear() {
        memory.clear();
        writesSincePrune = 0;
        SQLiteDatabase db = database();
        if (db != null) {
            try {
                db.delete(TABLE, null, null);
                diskEntryCount = 0;
                publishEntryCount();
            } catch (Throwable ignored) {
                // Cache clearing is best-effort if storage is unavailable.
            }
        }
    }

    @Nullable
    private SQLiteDatabase database() {
        if (database != null && database.isOpen()) return database;
        Context context = sContext;
        if (context == null) {
            ProjectLog.warnOnce("cache.database.context_missing",
                    "local translation cache database unavailable reason=target_context_missing");
            return null;
        }
        try {
            if (helper == null) helper = new DatabaseHelper(context);
            database = helper.getWritableDatabase();
            return database;
        } catch (Throwable failure) {
            database = null;
            ProjectLog.warnOnce("cache.database.open.failed",
                    "local translation cache database open failed errorClass="
                            + failure.getClass().getSimpleName());
            return null;
        }
    }

    private synchronized void closeDatabase() {
        if (database != null) {
            try {
                database.close();
            } catch (Throwable ignored) {
                // Best-effort close during runtime teardown.
            }
            database = null;
        }
        if (helper != null) {
            try {
                helper.close();
            } catch (Throwable ignored) {
                // Best-effort close during runtime teardown.
            }
            helper = null;
        }
    }

    /** Stop the debounced statistics worker during LSPosed hot reload. */
    private void closeStatisticsScheduler() {
        statisticsScheduler.shutdownNow();
        try {
            if (!statisticsScheduler.awaitTermination(500L, TimeUnit.MILLISECONDS)) {
                ProjectLog.warnOnce("cache.stats.scheduler.shutdown_timeout",
                        "local translation cache statistics scheduler shutdown timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stop IPC work owned by this cache generation during LSPosed hot reload. */
    private void closeCountPublisher() {
        countPublisher.shutdownNow();
        try {
            if (!countPublisher.awaitTermination(500L, TimeUnit.MILLISECONDS)) {
                ProjectLog.warnOnce("cache.count.publisher.shutdown_timeout",
                        "local translation cache count publisher shutdown timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** One immutable diagnostic event; queue rejection never blocks a Discord render thread. */
    private static final class DiagnosticLogTask implements Runnable {
        final Context context;
        final String modulePackageName;
        final int priority;
        final String tag;
        final String message;
        @Nullable final String requestId;

        DiagnosticLogTask(Context context, String modulePackageName, int priority,
                          String tag, String message, @Nullable String requestId) {
            this.context = context;
            this.modulePackageName = modulePackageName;
            this.priority = priority;
            this.tag = tag;
            this.message = message;
            this.requestId = requestId;
        }

        @Override public void run() {
            String processName = "unknown";
            try {
                String current = android.app.Application.getProcessName();
                if (current != null && !current.isEmpty()) processName = current;
            } catch (Throwable ignored) { }
            long dropped = DROPPED_DIAGNOSTIC_LOGS.getAndSet(0L);
            String storedMessage = dropped == 0L ? message
                    : "[diagnostic queue dropped " + dropped + " events] " + message;
            try {
                CacheCountProvider.publishLog(context, modulePackageName,
                        System.currentTimeMillis(), processName, priority, tag,
                        storedMessage, requestId == null ? "" : requestId);
            } catch (Throwable failure) {
                // Avoid ProjectLog here: reporting a failed log write through the same
                // transport would create a recursive IPC failure loop.
                android.util.Log.w("BoundlessChatDiscord",
                        "diagnostic log IPC failed errorClass="
                                + failure.getClass().getSimpleName());
            }
        }
    }

    private static final class DatabaseHelper extends SQLiteOpenHelper {
        DatabaseHelper(Context context) {
            super(context, DATABASE_NAME, null, 2);
            setWriteAheadLoggingEnabled(true);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + " ("
                    + "cache_key TEXT PRIMARY KEY NOT NULL,"
                    + "translated TEXT NOT NULL,"
                    + "last_access INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX idx_" + TABLE + "_last_access ON "
                    + TABLE + "(last_access)");
            createStatisticsTable(db);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (oldVersion < 2) {
                // Add aggregate statistics without rebuilding or deleting existing translations.
                createStatisticsTable(db);
            }
        }

        private void createStatisticsTable(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + STATS_TABLE + " ("
                    + "id INTEGER PRIMARY KEY CHECK(id=1),"
                    + "hits INTEGER NOT NULL DEFAULT 0,"
                    + "misses INTEGER NOT NULL DEFAULT 0,"
                    + "last_hit_at INTEGER NOT NULL DEFAULT 0)");
            db.execSQL("INSERT OR IGNORE INTO " + STATS_TABLE
                    + " (id, hits, misses, last_hit_at) VALUES (1, 0, 0, 0)");
        }
    }
}
