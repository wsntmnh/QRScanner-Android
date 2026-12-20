package com.shidongliang.qrscanner

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

val DIRECTIONS = listOf("入库", "出库", "移库", "电检", "维护")
// 线程安全的时间格式化（列表每行都用，避免反复创建 SimpleDateFormat）
val TIME_FORMATTER: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(java.time.ZoneId.systemDefault())
const val APPLE_EPOCH_MS = 978307200000L // 2001-01-01, Swift JSONEncoder Date default

data class ScanRecord(
    val id: String = UUID.randomUUID().toString().uppercase(),
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val source: String = "相机",
    val symbology: String = "未知",
    val direction: String? = null
) {
    val formattedTime: String get() = TIME_FORMATTER.format(java.time.Instant.ofEpochMilli(timestamp))
    val typeName: String get() = when {
        symbology.contains("车架号") -> "车架号"
        symbology in BARCODE_SYMBOLOGIES -> "条形码"
        else -> "二维码"
    }
}

val BARCODE_SYMBOLOGIES = setOf("EAN-8","EAN-13","UPC-E","Code 39","Code 93","Code 128",
    "Interleaved 2 of 5","ITF14","GS1 DataBar","GS1 DataBar Limited","GS1 DataBar Expanded")

object Vin {
    private val allowed = "ABCDEFGHJKLMNPRSTUVWXYZ0123456789".toSet()
    fun vinString(content: String): String? {
        val v = content.trim().uppercase()
        return if (v.length == 17 && v.all { it in allowed }) v else null
    }
    fun isValidCheckDigit(vin: String): Boolean {
        if (vin.length != 17) return false
        val values = mapOf('A' to 1,'B' to 2,'C' to 3,'D' to 4,'E' to 5,'F' to 6,'G' to 7,'H' to 8,
            'J' to 1,'K' to 2,'L' to 3,'M' to 4,'N' to 5,'P' to 7,'R' to 9,'S' to 2,'T' to 3,'U' to 4,
            'V' to 5,'W' to 6,'X' to 7,'Y' to 8,'Z' to 9)
        val weights = intArrayOf(8,7,6,5,4,3,2,10,0,9,8,7,6,5,4,3,2)
        var sum = 0
        for ((i, ch) in vin.withIndex()) {
            val v = if (ch.isDigit()) ch.digitToInt() else values[ch] ?: return false
            sum += v * weights[i]
        }
        val check = sum % 11
        val expected = if (check == 10) "X" else check.toString()
        return vin[8].toString() == expected
    }
    fun vinInText(content: String): String? {
        vinString(content)?.let { return it }
        val cleaned = content.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
        if (cleaned.length < 17) return null
        var first: String? = null
        for (start in 0..cleaned.length - 17) {
            val cand = cleaned.substring(start, start + 17)
            if (cand.any { it in "IOQ" }) continue
            if (isValidCheckDigit(cand)) return cand
            if (first == null) first = cand
        }
        return first
    }
    fun incompleteReason(vin: String): String? {
        val v = vin.trim().uppercase()
        if (v.length != 17) return "车架号不完整，应为 17 位（当前 ${v.length} 位），请重新扫描"
        if (!v.all { it in allowed }) return "车架号有无效字符，请重新扫描"
        if (!isValidCheckDigit(v)) return "车架号校验不正确，请重新扫描"
        return null
    }
    data class Match(val vin: String, val score: Int)
    fun bestMatch(text: String): Match? = candidates(text).firstOrNull()
    fun candidates(text: String): List<Match> {
        val upper = text.uppercase()
        val mappings = listOf(emptyMap<Char,Char>(), mapOf('O' to '0','I' to '1','Q' to '0'))
        val found = mutableMapOf<String,Int>()
        for (mapping in mappings) {
            val chars = upper.filter { it.isLetterOrDigit() }.map { mapping[it] ?: it }
            if (chars.size < 17) continue
            for (start in 0..chars.size - 17) {
                val vin = chars.subList(start, start + 17).joinToString("")
                if (!vin.all { it in allowed }) continue
                var score = 10
                if (isValidCheckDigit(vin)) score += 6
                if (vin.takeLast(6).all { it.isDigit() }) score += 2
                if (start == 0) score += 1
                found[vin] = maxOf(found[vin] ?: 0, score)
            }
        }
        val sorted = found.map { Match(it.key, it.value) }.sortedByDescending { it.score }.toMutableList()
        val top = sorted.firstOrNull()
        if (top != null && !isValidCheckDigit(top.vin)) {
            corrected(top.vin)?.let { sorted.add(0, Match(it, 15)) }
        }
        return sorted
    }
    private fun corrected(vin: String): String? {
        val conf = mapOf('5' to 'S','S' to '5','8' to 'B','B' to '8','2' to 'Z','Z' to '2','6' to 'G','G' to '6')
        for (i in vin.indices) {
            val alt = conf[vin[i]] ?: continue
            val fixed = vin.replaceRange(i, i + 1, alt.toString())
            if (fixed.all { it in allowed } && isValidCheckDigit(fixed)) return fixed
        }
        return null
    }
}

object BrandLookup {
    val builtin = mapOf("LSJEM" to "尚界","LSJEK" to "荣威","LSV" to "上汽大众","LFV" to "一汽-大众",
        "LSG" to "上汽通用","LSJ" to "上汽乘用车","LGB" to "东风日产","LGW" to "长城汽车","LVG" to "广汽丰田",
        "LHG" to "广汽本田","LFM" to "一汽丰田","LZW" to "上汽通用五菱","LVS" to "长安福特","LDC" to "神龙汽车")
    fun brandName(content: String, user: Map<String,String>): String? {
        val vin = Vin.vinString(content) ?: return null
        val p5 = vin.take(5); val p3 = vin.take(3)
        return user[p5] ?: builtin[p5] ?: user[p3] ?: builtin[p3]
    }
}

class RecordStore(context: Context) : SQLiteOpenHelper(context, "QRRecords.sqlite", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE records(id TEXT PRIMARY KEY, content TEXT, timestamp REAL, source TEXT, symbology TEXT, direction TEXT)")
        db.execSQL("CREATE TABLE brands(prefix TEXT PRIMARY KEY, name TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}
    @Synchronized fun allRecords(): List<ScanRecord> {
        val out = mutableListOf<ScanRecord>()
        readableDatabase.query("records", null, null, null, null, null, "timestamp DESC").use { c ->
            while (c.moveToNext()) out.add(ScanRecord(c.getString(0), c.getString(1),
                (c.getDouble(2) * 1000).toLong(), c.getString(3) ?: "相机", c.getString(4) ?: "未知",
                if (c.isNull(5)) null else c.getString(5)))
        }
        return out
    }
    @Synchronized fun insert(r: ScanRecord): Boolean {
        val v = ContentValues().apply {
            put("id", r.id); put("content", r.content); put("timestamp", r.timestamp / 1000.0)
            put("source", r.source); put("symbology", r.symbology)
            if (r.direction == null) putNull("direction") else put("direction", r.direction)
        }
        return writableDatabase.insertWithOnConflict("records", null, v, SQLiteDatabase.CONFLICT_IGNORE) >= 0
    }
    @Synchronized fun updateDirection(id: String, direction: String?) {
        val v = ContentValues().apply { if (direction == null) putNull("direction") else put("direction", direction) }
        writableDatabase.update("records", v, "id=?", arrayOf(id))
    }
    @Synchronized fun delete(id: String) { writableDatabase.delete("records", "id=?", arrayOf(id)) }
    @Synchronized fun deleteAll() { writableDatabase.delete("records", null, null) }
    @Synchronized fun brandMap(): Map<String,String> {
        val out = mutableMapOf<String,String>()
        readableDatabase.query("brands", null, null, null, null, null, null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
        }
        return out
    }
    @Synchronized fun saveBrandMap(map: Map<String,String>) {
        val db = writableDatabase; db.beginTransaction()
        try { db.delete("brands", null, null)
            for ((k, v) in map) db.insert("brands", null, ContentValues().apply { put("prefix", k); put("name", v) })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}

class Settings(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var autoSavePhoto: Boolean get() = prefs.getBoolean("auto_save_photo_enabled", false)
        set(v) = prefs.edit().putBoolean("auto_save_photo_enabled", v).apply()
    var manualPhotoVIN: Boolean get() = prefs.getBoolean("manual_photo_vin_enabled", true)
        set(v) = prefs.edit().putBoolean("manual_photo_vin_enabled", v).apply()
    var recognizeAnyCode: Boolean get() = prefs.getBoolean("recognize_any_code", true)
        set(v) = prefs.edit().putBoolean("recognize_any_code", v).apply()
    var scanGlassTransparency: Float get() = prefs.getFloat("scan_glass_transparency", 0.4f)
        set(v) = prefs.edit().putFloat("scan_glass_transparency", v).apply()
    var photoQuality: String get() = prefs.getString("photo_quality_preset", "最高") ?: "最高"
        set(v) = prefs.edit().putString("photo_quality_preset", v).apply()
    var flashMode: String get() = prefs.getString("flash_mode", "自动") ?: "自动"
        set(v) = prefs.edit().putString("flash_mode", v).apply()
    var watermarkFontSize: String get() = prefs.getString("watermark_font_size", "中") ?: "中"
        set(v) = prefs.edit().putString("watermark_font_size", v).apply()
    var watermarkFontScale: Float get() = prefs.getFloat("watermark_font_scale", 1f)
        set(v) = prefs.edit().putFloat("watermark_font_scale", v).apply()
    var watermarkColor: String get() = prefs.getString("watermark_color_key", "白色") ?: "白色"
        set(v) = prefs.edit().putString("watermark_color_key", v).apply()
    var watermarkCustomColorHex: String? get() = prefs.getString("watermark_custom_color_hex", null)
        set(v) { val e = prefs.edit(); if (v == null) e.remove("watermark_custom_color_hex") else e.putString("watermark_custom_color_hex", v); e.apply() }
    var showLocationInWatermark: Boolean get() = prefs.getBoolean("show_location_in_watermark", false)
        set(v) = prefs.edit().putBoolean("show_location_in_watermark", v).apply()
    var customLocationText: String get() = prefs.getString("custom_location_text", "") ?: ""
        set(v) = prefs.edit().putString("custom_location_text", v).apply()
    /** 文字签名：姓名文字 + 字体族名，绘制在照片右下角；随备份一起导出/导入。空文字 = 无签名 */
    var signatureText: String get() = prefs.getString("watermark_signature_text", "") ?: ""
        set(v) = prefs.edit().putString("watermark_signature_text", v).apply()
    var signatureFont: String get() = prefs.getString("watermark_signature_font", "sans-serif") ?: "sans-serif"
        set(v) = prefs.edit().putString("watermark_signature_font", v).apply()
    var favoritePlaces: List<String>
        get() = (prefs.getString("favorite_place_ids", "") ?: "").split("\n").filter { it.isNotEmpty() }
        set(v) = prefs.edit().putString("favorite_place_ids", v.joinToString("\n")).apply()

    val backupKeys = listOf("auto_save_photo_enabled","photo_quality_preset","watermark_font_size",
        "show_location_in_watermark","custom_location_text","watermark_color_key","watermark_font_scale",
        "watermark_custom_color_hex","recognize_any_code","scan_glass_transparency","flash_mode","manual_photo_vin_enabled",
        "watermark_signature_text","watermark_signature_font")
    fun exportForBackup(): Map<String,String> {
        val out = mutableMapOf<String,String>()
        for (k in backupKeys) {
            if (!prefs.contains(k)) continue
            when (val v = prefs.all[k]) {
                is Boolean -> out[k] = "b:" + if (v) "1" else "0"
                is Float -> out[k] = "d:$v"
                is Int -> out[k] = "i:$v"
                is String -> out[k] = "s:$v"
            }
        }
        return out
    }
    fun applyFromBackup(values: Map<String,String>): Int {
        val e = prefs.edit(); var n = 0
        for ((k, raw) in values) {
            if (k !in backupKeys || raw.length < 2) continue
            val body = raw.substring(2)
            when (raw[0]) {
                'b' -> if (body == "0" || body == "1") { e.putBoolean(k, body == "1"); n++ }
                'd' -> body.toFloatOrNull()?.let { if (it.isFinite()) { e.putFloat(k, it); n++ } }
                'i' -> body.toIntOrNull()?.let { e.putInt(k, it); n++ }
                's' -> { if (body.isEmpty()) e.remove(k) else e.putString(k, body); n++ }
            }
        }
        e.apply(); return n
    }
}

object BackupCrypto {
    private val magic = "QRBKP1".toByteArray(Charsets.UTF_8)
    fun isEncrypted(data: ByteArray) = data.size > magic.size && data.copyOfRange(0, magic.size).contentEquals(magic)
    private fun derive(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, 100_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
    fun encrypt(plaintext: ByteArray, password: String): ByteArray? = try {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derive(password, salt), "AES"), GCMParameterSpec(128, nonce))
        magic + salt + nonce + cipher.doFinal(plaintext) // nonce+ciphertext+tag == CryptoKit combined
    } catch (e: Exception) { null }
    fun decrypt(data: ByteArray, password: String): ByteArray? = try {
        if (!isEncrypted(data) || data.size <= magic.size + 16 + 12 + 16) null else {
            val salt = data.copyOfRange(magic.size, magic.size + 16)
            val nonce = data.copyOfRange(magic.size + 16, magic.size + 28)
            val body = data.copyOfRange(magic.size + 28, data.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(derive(password, salt), "AES"), GCMParameterSpec(128, nonce))
            cipher.doFinal(body)
        }
    } catch (e: Exception) { null }
}

/** 备份密码存 Android Keystore 加密后落盘（对应 iOS 钥匙串，本机专用） */
object BackupPasswordStore {
    private const val ALIAS = "qrscanner-backup-password"
    private fun key(): javax.crypto.SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun save(context: Context, password: String): Boolean = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val stored = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(password.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        context.getSharedPreferences("secure", Context.MODE_PRIVATE).edit().putString("backup_password", stored).apply(); true
    } catch (e: Exception) { false }
    fun load(context: Context): String? = try {
        val stored = context.getSharedPreferences("secure", Context.MODE_PRIVATE).getString("backup_password", null)
        val parts = stored?.split(":") ?: emptyList()
        if (parts.size != 2) throw IllegalStateException("no password")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (e: Exception) { null }
}

object BackupJson {
    fun make(records: List<ScanRecord>, brands: Map<String,String>, settings: Map<String,String>): ByteArray {
        val arr = JSONArray()
        for (r in records) {
            val o = JSONObject()
            o.put("id", r.id); o.put("content", r.content)
            o.put("timestamp", (r.timestamp - APPLE_EPOCH_MS) / 1000.0)
            o.put("source", r.source); o.put("symbology", r.symbology)
            if (r.direction != null) o.put("direction", r.direction)
            arr.put(o)
        }
        val root = JSONObject()
        root.put("records", arr)
        root.put("brands", JSONObject(brands))
        root.put("savedAt", (System.currentTimeMillis() - APPLE_EPOCH_MS) / 1000.0)
        root.put("settings", JSONObject(settings))
        return root.toString().toByteArray(Charsets.UTF_8)
    }
    data class Snapshot(val records: List<ScanRecord>, val brands: Map<String,String>, val settings: Map<String,String>)
    fun parse(data: ByteArray): Snapshot? = try {
        val text = String(data, Charsets.UTF_8).trim()
        if (text.startsWith("[")) {
            Snapshot(parseRecords(JSONArray(text)), emptyMap(), emptyMap())
        } else {
            val root = JSONObject(text)
            val brands = mutableMapOf<String,String>()
            root.optJSONObject("brands")?.let { b -> b.keys().forEach { brands[it] = b.optString(it) } }
            val settings = mutableMapOf<String,String>()
            root.optJSONObject("settings")?.let { s -> s.keys().forEach { settings[it] = s.optString(it) } }
            Snapshot(parseRecords(root.optJSONArray("records") ?: JSONArray()), brands, settings)
        }
    } catch (e: Exception) { null }
    private fun parseRecords(arr: JSONArray): List<ScanRecord> {
        val out = mutableListOf<ScanRecord>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val tsRaw = o.optDouble("timestamp", 0.0)
            // Swift Date: seconds since 2001. Values that look like Unix seconds/ms also tolerated.
            val ts = when {
                tsRaw > 1e12 -> tsRaw.toLong()
                tsRaw > 1e9 -> (tsRaw * 1000).toLong()
                else -> (tsRaw * 1000).toLong() + APPLE_EPOCH_MS
            }
            out.add(ScanRecord(
                id = o.optString("id").ifEmpty { UUID.randomUUID().toString().uppercase() },
                content = o.optString("content"), timestamp = ts,
                source = o.optString("source", "相机"), symbology = o.optString("symbology", "未知"),
                direction = if (o.has("direction") && !o.isNull("direction")) o.optString("direction") else null))
        }
        return out
    }
}
