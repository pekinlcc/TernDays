package app.terndays.android.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.terndays.core.Anchors
import app.terndays.core.CityMatcher
import app.terndays.core.DayOverride
import app.terndays.core.HistoryReplay
import app.terndays.core.MergeRules
import app.terndays.core.OverrideScope
import app.terndays.core.Punch
import app.terndays.core.PendingPunch
import app.terndays.core.Slot
import app.terndays.core.TravelRules
import java.time.LocalDate

/** 本地 SQLite 存储：打卡记录 + 手动补记。同一 (日期, 时段) 只保留最早插入的一条。 */
class PunchDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "terndays.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE punch(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                local_date TEXT NOT NULL,
                slot TEXT NOT NULL,
                epoch_ms INTEGER NOT NULL,
                zone_id TEXT NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                accuracy REAL,
                city_key TEXT NOT NULL,
                city_name TEXT NOT NULL,
                delayed INTEGER NOT NULL DEFAULT 0,
                from_cache INTEGER NOT NULL DEFAULT 0,
                via_context INTEGER NOT NULL DEFAULT 0,
                recovered_from TEXT,
                UNIQUE(local_date, slot) ON CONFLICT IGNORE
            )""",
        )
        db.execSQL(
            """CREATE TABLE day_override(
                local_date TEXT NOT NULL,
                scope TEXT NOT NULL DEFAULT 'FULL',
                city_key TEXT NOT NULL,
                city_name TEXT NOT NULL,
                PRIMARY KEY(local_date, scope)
            )""",
        )
        createReviews(db)
    }

    private fun createReviews(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE punch_review(
                local_date TEXT NOT NULL, slot TEXT NOT NULL, reason TEXT NOT NULL,
                attempts INTEGER NOT NULL, last_attempt_ms INTEGER NOT NULL,
                city_key TEXT, city_name TEXT, PRIMARY KEY(local_date, slot)
            )""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE punch ADD COLUMN via_context INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            // day_override 升级为 (日期, 范围) 复合主键,旧数据全部视为整天更正
            db.execSQL("ALTER TABLE day_override RENAME TO day_override_v2")
            db.execSQL(
                """CREATE TABLE day_override(
                    local_date TEXT NOT NULL,
                    scope TEXT NOT NULL DEFAULT 'FULL',
                    city_key TEXT NOT NULL,
                    city_name TEXT NOT NULL,
                    PRIMARY KEY(local_date, scope)
                )""",
            )
            db.execSQL(
                "INSERT INTO day_override(local_date, scope, city_key, city_name) " +
                    "SELECT local_date, 'FULL', city_key, city_name FROM day_override_v2",
            )
            db.execSQL("DROP TABLE day_override_v2")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE punch ADD COLUMN recovered_from TEXT")
            createReviews(db)
        }
    }

    private val punchColumns =
        "local_date, slot, epoch_ms, zone_id, lat, lng, accuracy, city_key, city_name, delayed, from_cache, via_context, recovered_from"

    private fun Cursor.readPunch() = Punch(
        localDate = LocalDate.parse(getString(0)),
        slot = Slot.valueOf(getString(1)),
        epochMs = getLong(2),
        zoneId = getString(3),
        lat = getDouble(4),
        lng = getDouble(5),
        accuracyM = if (isNull(6)) null else getDouble(6),
        cityKey = getString(7),
        cityName = getString(8),
        delayed = getInt(9) == 1,
        fromCache = getInt(10) == 1,
        viaContext = getInt(11) == 1,
        recoveredFrom = getString(12)?.let(TravelRules.Reason::valueOf),
    )

    private fun queryPunches(where: String, args: Array<String>?): List<Punch> =
        readableDatabase.rawQuery("SELECT $punchColumns FROM punch $where", args).use { c ->
            val out = ArrayList<Punch>(c.count)
            while (c.moveToNext()) out.add(c.readPunch())
            out
        }

    /** @return true = 新插入；false = 该时段已有记录（被忽略） */
    fun insertPunch(p: Punch): Boolean {
        val values = ContentValues().apply {
            put("local_date", p.localDate.toString())
            put("slot", p.slot.name)
            put("epoch_ms", p.epochMs)
            put("zone_id", p.zoneId)
            put("lat", p.lat)
            put("lng", p.lng)
            put("accuracy", p.accuracyM)
            put("city_key", p.cityKey)
            put("city_name", p.cityName)
            put("delayed", if (p.delayed) 1 else 0)
            put("from_cache", if (p.fromCache) 1 else 0)
            put("via_context", if (p.viaContext) 1 else 0)
            put("recovered_from", p.recoveredFrom?.name)
        }
        val db = writableDatabase
        val inserted = db.insertWithOnConflict("punch", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        if (inserted) db.delete("punch_review", "local_date=? AND slot=?", arrayOf(p.localDate.toString(), p.slot.name))
        return inserted
    }

    /** 已确认的时段不会被后台重试占用。更正只遮住待确认项，撤销时可以还原。 */
    fun isSettled(date: LocalDate, slot: Slot): Boolean =
        hasPunch(date, slot) || overrideScopesFor(date).any {
            it == OverrideScope.FULL || it.name == slot.name
        }

    fun reviews(): List<PendingPunch> = readableDatabase.rawQuery(
        """SELECT local_date, slot, reason, attempts, last_attempt_ms, city_key, city_name FROM punch_review r
           WHERE NOT EXISTS (SELECT 1 FROM day_override o WHERE o.local_date=r.local_date
                             AND (o.scope='FULL' OR o.scope=r.slot))
           ORDER BY local_date DESC, slot""", null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(PendingPunch(
                LocalDate.parse(c.getString(0)), Slot.valueOf(c.getString(1)), TravelRules.Reason.valueOf(c.getString(2)),
                c.getInt(3), c.getLong(4), c.getString(5), c.getString(6),
            ))
        }
    }

    private fun saveReview(r: PendingPunch, replace: Boolean): Boolean {
        val values = ContentValues().apply {
            put("local_date", r.date.toString())
            put("slot", r.slot.name)
            put("reason", r.reason.name)
            put("attempts", r.attempts)
            put("last_attempt_ms", r.lastAttemptMs)
            put("city_key", r.cityKey)
            put("city_name", r.cityName)
        }
        return writableDatabase.insertWithOnConflict("punch_review", null, values,
            if (replace) SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    /** 与手动更正、导入串行，在同一事务内重新确认时段仍为空。 */
    fun saveAttempt(punch: Punch?, review: PendingPunch?): Boolean {
        require((punch == null) != (review == null))
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (isSettled(punch?.localDate ?: review!!.date, punch?.slot ?: review!!.slot)) return false
            if (punch != null) {
                if (!insertPunch(punch)) return false
            } else saveReview(review!!, replace = true)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    /** 全库最早一条记录(打卡或手动更正)的日期:跨年后 1 月初的漏记要靠它才认得出来。 */
    fun earliestRecordDate(): LocalDate? =
        readableDatabase.rawQuery(
            "SELECT MIN(d) FROM (SELECT MIN(local_date) AS d FROM punch UNION ALL SELECT MIN(local_date) FROM day_override " +
                "UNION ALL SELECT MIN(local_date) FROM punch_review)",
            null,
        ).use { c ->
            if (c.moveToNext() && !c.isNull(0)) runCatching { LocalDate.parse(c.getString(0)) }.getOrNull() else null
        }

    fun hasAnyPunch(): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM punch UNION ALL SELECT 1 FROM punch_review LIMIT 1", null).use { it.moveToFirst() }

    fun hasPunch(date: LocalDate, slot: Slot): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM punch WHERE local_date=? AND slot=? LIMIT 1",
            arrayOf(date.toString(), slot.name),
        ).use { it.moveToFirst() }

    /**
     * 行程连续性锚点:最近一条**非改判**(via_context=0)且解析成功的打卡。
     * 被连续性/误差圈粘住的点不作锚,36h 上限才能真正限制整条粘滞链。
     * 若锚点当日已被手动更正,调用方应以更正城市为准(见 [overrideFor])。
     */
    /**
     * 行程连续性锚点:最近一条解析成功、非改判、且**不晚于现在**的打卡(口径同 :core Anchors.pick)。
     * 系统时间被拨到未来时打下的记录不能当锚,否则链龄为负、粘滞链永不过期。
     */
    fun latestAnchorPunch(nowMs: Long = System.currentTimeMillis()): Punch? =
        queryPunches(
            "WHERE city_key != 'unknown' AND via_context = 0 AND epoch_ms <= ? ORDER BY epoch_ms DESC LIMIT 1",
            arrayOf((nowMs + Anchors.SKEW_MS).toString()),
        ).firstOrNull()

    /** 打卡时刻晚于现在的记录(系统时间曾被拨到未来),界面提示用户确认或清理。 */
    fun futurePunches(nowMs: Long = System.currentTimeMillis()): List<Punch> =
        queryPunches("WHERE epoch_ms > ? ORDER BY epoch_ms", arrayOf((nowMs + Anchors.SKEW_MS).toString()))

    /** 按 (日期, 时段, 时刻) 精确删除若干条打卡。 */
    fun deletePunches(list: List<Punch>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (p in list) {
                db.delete(
                    "punch", "local_date=? AND slot=? AND epoch_ms=?",
                    arrayOf(p.localDate.toString(), p.slot.name, p.epochMs.toString()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun recordCount(): Int =
        readableDatabase.rawQuery(
            "SELECT (SELECT COUNT(*) FROM punch) + (SELECT COUNT(*) FROM day_override) + (SELECT COUNT(*) FROM punch_review)", null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** 清除本机全部打卡与手动记录(设置 → 数据 → 清除,两次确认之后)。 */
    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("punch", null, null)
            db.delete("day_override", null, null)
            db.delete("punch_review", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 该日的整天更正(锚点参照只认整天更正;半天更正不整体改写当日城市)。 */
    fun overrideFor(date: LocalDate): DayOverride? =
        readableDatabase.rawQuery(
            "SELECT local_date, city_key, city_name, scope FROM day_override WHERE local_date=? AND scope='FULL'",
            arrayOf(date.toString()),
        ).use { c ->
            if (c.moveToNext()) readOverride(c) else null
        }

    private fun readOverride(c: Cursor) = DayOverride(
        localDate = LocalDate.parse(c.getString(0)),
        cityKey = c.getString(1),
        cityName = c.getString(2),
        scope = OverrideScope.valueOf(c.getString(3)),
    )

    fun punchesForYear(year: Int): List<Punch> =
        queryPunches("WHERE local_date LIKE ? ORDER BY local_date, slot", arrayOf("$year-%"))

    fun allPunches(): List<Punch> = queryPunches("ORDER BY local_date, slot", null)

    fun allOverrides(): List<DayOverride> =
        readableDatabase.rawQuery("SELECT local_date, city_key, city_name, scope FROM day_override", null).use { c ->
            val out = ArrayList<DayOverride>(c.count)
            while (c.moveToNext()) out.add(readOverride(c))
            out
        }

    /**
     * 城市库升级/导入后的历史重解析:按时间**重放**并走与实时打卡相同的交叉验证
     * (HistoryReplay),而不是裸最近邻。手动更正不动。@return 城市被修正的记录数。
     */
    fun replayResolveAll(matcher: CityMatcher): Int {
        val items = readableDatabase.rawQuery(
            "SELECT id, local_date, epoch_ms, lat, lng, accuracy, city_key, city_name FROM punch",
            null,
        ).use { c ->
            val out = ArrayList<HistoryReplay.Item>(c.count)
            while (c.moveToNext()) {
                out.add(
                    HistoryReplay.Item(
                        id = c.getLong(0),
                        localDate = LocalDate.parse(c.getString(1)),
                        epochMs = c.getLong(2),
                        lat = c.getDouble(3),
                        lng = c.getDouble(4),
                        accuracyM = if (c.isNull(5)) null else c.getDouble(5),
                        cityKey = c.getString(6),
                        cityName = c.getString(7),
                    ),
                )
            }
            out
        }
        if (items.isEmpty()) return 0
        val existingOverrides = allOverrides()
        val overrides = existingOverrides.filter { it.scope == OverrideScope.FULL }.associate { it.localDate to it.cityKey }
        val outcomes = HistoryReplay.replay(matcher, items, overrides)

        val db = writableDatabase
        var changed = 0
        db.beginTransaction()
        try {
            for (o in outcomes) {
                val values = ContentValues().apply {
                    put("via_context", if (o.viaContext) 1 else 0)
                    if (o.changed) {
                        put("city_key", o.cityKey)
                        put("city_name", o.cityName)
                    }
                }
                db.update("punch", values, "id=?", arrayOf(o.id.toString()))
                if (o.changed) changed++
            }
            // 手动更正里存的城市名也跟着城市库走:否则改名后同一 cityKey 在打卡日与更正日显示两个名字
            for (ov in existingOverrides) {
                val name = matcher.nameOf(ov.cityKey) ?: continue
                if (name == ov.cityName) continue
                db.update(
                    "day_override",
                    ContentValues().apply { put("city_name", name) },
                    "local_date=? AND scope=?",
                    arrayOf(ov.localDate.toString(), ov.scope.name),
                )
                changed++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return changed
    }

    /**
     * @param punchesConflicting / overridesConflicting 跳过的那些里「键相同、城市不同」的条数
     *   (完全相同的只是重复,不算冲突),结果页据此说明「已保留本机版本」。
     */
    data class MergeResult(
        val punchesAdded: Int,
        val punchesSkipped: Int,
        val overridesAdded: Int,
        val overridesSkipped: Int,
        val punchesConflicting: Int = 0,
        val overridesConflicting: Int = 0,
        val reviewsAdded: Int = 0,
    ) {
        val totalAdded get() = punchesAdded + overridesAdded + reviewsAdded
    }

    /**
     * 迁移导入合并:打卡按 (日期, 时段)、手动记录按 (日期, 范围) 去重,本机已有的一律保留;
     * 合并判定见 :core MergeRules(双端同一套,且不破坏整天/半天互斥)。
     * 单事务执行,失败整体回滚。
     */
    fun mergeImported(punches: List<Punch>, overrides: List<DayOverride>, reviews: List<PendingPunch> = emptyList()): MergeResult {
        val db = writableDatabase
        var pAdd = 0
        var pSkip = 0
        var oAdd = 0
        var oSkip = 0
        var pConflict = 0
        var oConflict = 0
        var reviewsAdded = 0
        db.beginTransaction()
        try {
            for (p in punches) {
                if (insertPunch(p)) {
                    pAdd++
                } else {
                    pSkip++
                    val local = queryPunches(
                        "WHERE local_date=? AND slot=? ORDER BY epoch_ms LIMIT 1",
                        arrayOf(p.localDate.toString(), p.slot.name),
                    ).firstOrNull()
                    if (local != null && MergeRules.isConflict(local, p)) pConflict++
                }
            }
            for (o in overrides) {
                // 按 (日期, 范围) 判定:本机已有的保留,另半天可以补进来,
                // 但绝不让导入把整天与半天更正凑到同一天(见 MergeRules)
                if (MergeRules.shouldImportOverride(overrideScopesFor(o.localDate), o.scope)) {
                    val values = ContentValues().apply {
                        put("local_date", o.localDate.toString())
                        put("scope", o.scope.name)
                        put("city_key", o.cityKey)
                        put("city_name", o.cityName)
                    }
                    db.insertWithOnConflict("day_override", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                    oAdd++
                } else {
                    oSkip++
                    // 冲突 = 键(日期 + 范围)相同而城市不同(:core MergeRules.isConflict 的口径,与 iOS 一致);
                    // 因整天 / 半天互斥而跳过的不算「与旧手机不一致」
                    val local = overridesOn(listOf(o.localDate)).firstOrNull { it.scope == o.scope }
                    if (local != null && MergeRules.isConflict(local, o)) oConflict++
                }
            }
            for (review in reviews) {
                if (!isSettled(review.date, review.slot) && saveReview(review, replace = false)) reviewsAdded++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return MergeResult(pAdd, pSkip, oAdd, oSkip, pConflict, oConflict, reviewsAdded)
    }

    fun overridesForYear(year: Int): List<DayOverride> =
        readableDatabase.rawQuery(
            "SELECT local_date, city_key, city_name, scope FROM day_override WHERE local_date LIKE ?",
            arrayOf("$year-%"),
        ).use { c ->
            val out = ArrayList<DayOverride>(c.count)
            while (c.moveToNext()) out.add(readOverride(c))
            out
        }

    /** 该日期已有的更正范围(迁移合并判定用,见 MergeRules)。 */
    fun overrideScopesFor(date: LocalDate): Set<OverrideScope> =
        readableDatabase.rawQuery(
            "SELECT scope FROM day_override WHERE local_date=?",
            arrayOf(date.toString()),
        ).use { c ->
            val out = LinkedHashSet<OverrideScope>()
            while (c.moveToNext()) {
                runCatching { OverrideScope.valueOf(c.getString(0)) }.getOrNull()?.let { out.add(it) }
            }
            out
        }

    fun setOverride(o: DayOverride) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // 整天与半天更正互斥:写整天时清掉半天,写半天时清掉整天
            if (o.scope == OverrideScope.FULL) {
                db.delete("day_override", "local_date=?", arrayOf(o.localDate.toString()))
            } else {
                db.delete("day_override", "local_date=? AND scope='FULL'", arrayOf(o.localDate.toString()))
            }
            val values = ContentValues().apply {
                put("local_date", o.localDate.toString())
                put("scope", o.scope.name)
                put("city_key", o.cityKey)
                put("city_name", o.cityName)
            }
            db.insertWithOnConflict("day_override", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 若干天的全部更正(撤销用的快照)。 */
    fun overridesOn(dates: Collection<LocalDate>): List<DayOverride> {
        if (dates.isEmpty()) return emptyList()
        // 按起止日期查再在内存里过滤:IN (?,?,…) 每个日期一个变量,几年的区间补记会超过
        // Android 8–11 自带 SQLite 的 999 个变量上限直接抛异常(日期按 ISO 字符串比较即可)
        val wanted = dates.toHashSet()
        return readableDatabase.rawQuery(
            "SELECT local_date, city_key, city_name, scope FROM day_override WHERE local_date BETWEEN ? AND ?",
            arrayOf(dates.min().toString(), dates.max().toString()),
        ).use { c ->
            val out = ArrayList<DayOverride>()
            while (c.moveToNext()) readOverride(c).takeIf { it.localDate in wanted }?.let { out.add(it) }
            out
        }
    }

    /** 一次写入多条更正(区间补记):单事务,逐条遵守整天 / 半天互斥(同 [setOverride])。 */
    fun setOverrides(list: List<DayOverride>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            list.forEach { setOverride(it) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 撤销:把这些日期的更正整体换回快照。 */
    fun replaceOverrides(dates: Collection<LocalDate>, snapshot: List<DayOverride>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            dates.forEach { db.delete("day_override", "local_date=?", arrayOf(it.toString())) }
            for (o in snapshot) {
                val values = ContentValues().apply {
                    put("local_date", o.localDate.toString())
                    put("scope", o.scope.name)
                    put("city_key", o.cityKey)
                    put("city_name", o.cityName)
                }
                db.insertWithOnConflict("day_override", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 恢复整天自动判定:删除该日全部手动更正。 */
    fun removeOverride(date: LocalDate) {
        writableDatabase.delete("day_override", "local_date=?", arrayOf(date.toString()))
    }

    /** 删除单条(某日某范围)的手动更正。 */
    fun removeOverride(date: LocalDate, scope: OverrideScope) {
        writableDatabase.delete("day_override", "local_date=? AND scope=?", arrayOf(date.toString(), scope.name))
    }

    /** 有数据的年份（含当前年），降序。 */
    fun yearsWithData(currentYear: Int): List<Int> {
        val years = sortedSetOf(currentYear)
        readableDatabase.rawQuery("SELECT DISTINCT substr(local_date,1,4) FROM punch", null).use { c ->
            while (c.moveToNext()) c.getString(0).toIntOrNull()?.let(years::add)
        }
        readableDatabase.rawQuery("SELECT DISTINCT substr(local_date,1,4) FROM day_override", null).use { c ->
            while (c.moveToNext()) c.getString(0).toIntOrNull()?.let(years::add)
        }
        readableDatabase.rawQuery("SELECT DISTINCT substr(local_date,1,4) FROM punch_review", null).use { c ->
            while (c.moveToNext()) c.getString(0).toIntOrNull()?.let(years::add)
        }
        // TreeSet.reversed 在旧 Android 上没有实现。
        return years.descendingSet().toList()
    }

    companion object {
        @Volatile private var instance: PunchDb? = null

        fun get(context: Context): PunchDb =
            instance ?: synchronized(this) {
                instance ?: PunchDb(context).also { instance = it }
            }
    }
}
