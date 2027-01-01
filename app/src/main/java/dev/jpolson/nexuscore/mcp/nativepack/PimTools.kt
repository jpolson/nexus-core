package dev.jpolson.nexuscore.mcp.nativepack

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Layer 1 PIM & Communications helper wrapping Contacts, SMS, Call Log, Dial/Call, and Calendar.
 */
class PimTools(private val context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    fun execute(
        kind: String,
        op: String,
        query: String?,
        recipient: String?,
        body: String?,
        title: String?,
        startEpochMs: Long?,
        endEpochMs: Long?
    ): Pair<Boolean, String> {
        val k = kind.lowercase(Locale.ROOT).trim()
        val o = op.lowercase(Locale.ROOT).trim()
        return when (k) {
            "contacts" -> handleContacts(o, query)
            "sms" -> handleSms(o, query, recipient, body)
            "calls" -> handleCalls(o, query, recipient)
            "calendar" -> handleCalendar(o, query, title, body, startEpochMs, endEpochMs)
            else -> true to "Unknown pim kind '$kind'. Use: contacts|sms|calls|calendar."
        }
    }

    private fun hasPerm(perm: String): Boolean =
        appContext.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun handleContacts(op: String, query: String?): Pair<Boolean, String> {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
            return true to "PERMISSION_REQUIRED: READ_CONTACTS not granted."
        }
        val cleanQuery = query.orEmpty().trim()
        val selection = if (cleanQuery.isNotEmpty()) {
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        } else {
            null
        }
        val selArgs = if (cleanQuery.isNotEmpty()) {
            arrayOf("%$cleanQuery%", "%$cleanQuery%")
        } else {
            null
        }

        val rows = mutableListOf<String>()
        runCatching {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                selection,
                selArgs,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext() && rows.size < 25) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val num = if (numIdx >= 0) cursor.getString(numIdx).orEmpty() else ""
                    rows.add("$name: $num")
                }
            }
        }.onFailure { err ->
            return true to "Contacts query failed: ${err.message}"
        }
        return if (rows.isEmpty()) {
            false to "CONTACTS (op=$op): 0 matches."
        } else {
            false to "CONTACTS (${rows.size}):\n" + rows.joinToString("\n")
        }
    }

    private fun handleSms(
        op: String,
        query: String?,
        recipient: String?,
        body: String?
    ): Pair<Boolean, String> {
        return when (op) {
            "read", "search", "list" -> {
                if (!hasPerm(Manifest.permission.READ_SMS)) {
                    return true to "PERMISSION_REQUIRED: READ_SMS not granted."
                }
                val clean = query.orEmpty().trim()
                val selection = if (clean.isNotEmpty()) {
                    "${Telephony.Sms.ADDRESS} LIKE ? OR ${Telephony.Sms.BODY} LIKE ?"
                } else {
                    null
                }
                val args = if (clean.isNotEmpty()) arrayOf("%$clean%", "%$clean%") else null
                val msgs = mutableListOf<String>()
                runCatching {
                    appContext.contentResolver.query(
                        Telephony.Sms.CONTENT_URI,
                        arrayOf(
                            Telephony.Sms.ADDRESS,
                            Telephony.Sms.BODY,
                            Telephony.Sms.DATE,
                            Telephony.Sms.TYPE
                        ),
                        selection,
                        args,
                        "${Telephony.Sms.DATE} DESC"
                    )?.use { c ->
                        val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                        val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                        val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
                        val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                        while (c.moveToNext() && msgs.size < 15) {
                            val addr = if (addrIdx >= 0) c.getString(addrIdx).orEmpty() else "?"
                            val txt = if (bodyIdx >= 0) c.getString(bodyIdx).orEmpty().take(180) else ""
                            val ts = if (dateIdx >= 0) dateFmt.format(Date(c.getLong(dateIdx))) else ""
                            val dir = if (typeIdx >= 0 && c.getInt(typeIdx) == Telephony.Sms.MESSAGE_TYPE_SENT) "OUT" else "IN"
                            msgs.add("[$dir $ts] $addr: $txt")
                        }
                    }
                }.onFailure { err ->
                    return true to "SMS read failed: ${err.message}"
                }
                false to if (msgs.isEmpty()) "SMS: 0 messages matched." else msgs.joinToString("\n")
            }

            "send" -> {
                if (!hasPerm(Manifest.permission.SEND_SMS)) {
                    return true to "PERMISSION_REQUIRED: SEND_SMS not granted."
                }
                val to = recipient.orEmpty().trim()
                val text = body.orEmpty().trim()
                if (to.isEmpty() || text.isEmpty()) {
                    return true to "sms send requires both recipient and body."
                }
                return runCatching {
                    val smsManager = appContext.getSystemService(SmsManager::class.java)
                        ?: throw IllegalStateException("SmsManager unavailable")
                    val parts = smsManager.divideMessage(text)
                    if (parts.size > 1) {
                        smsManager.sendMultipartTextMessage(to, null, parts, null, null)
                    } else {
                        smsManager.sendTextMessage(to, null, text, null, null)
                    }
                    false to "SMS sent to $to (${text.length} chars)."
                }.getOrElse { err ->
                    true to "SMS send failed: ${err.message}"
                }
            }

            else -> true to "Unknown sms op '$op'. Use: read|search|send."
        }
    }

    private fun handleCalls(op: String, query: String?, recipient: String?): Pair<Boolean, String> {
        return when (op) {
            "read", "list", "search" -> {
                if (!hasPerm(Manifest.permission.READ_CALL_LOG)) {
                    return true to "PERMISSION_REQUIRED: READ_CALL_LOG not granted."
                }
                val clean = query.orEmpty().trim()
                val sel = if (clean.isNotEmpty()) {
                    "${CallLog.Calls.CACHED_NAME} LIKE ? OR ${CallLog.Calls.NUMBER} LIKE ?"
                } else {
                    null
                }
                val args = if (clean.isNotEmpty()) arrayOf("%$clean%", "%$clean%") else null
                val rows = mutableListOf<String>()
                runCatching {
                    appContext.contentResolver.query(
                        CallLog.Calls.CONTENT_URI,
                        arrayOf(
                            CallLog.Calls.NUMBER,
                            CallLog.Calls.CACHED_NAME,
                            CallLog.Calls.TYPE,
                            CallLog.Calls.DATE,
                            CallLog.Calls.DURATION
                        ),
                        sel,
                        args,
                        "${CallLog.Calls.DATE} DESC"
                    )?.use { c ->
                        val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
                        val nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                        val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
                        val dateIdx = c.getColumnIndex(CallLog.Calls.DATE)
                        val durIdx = c.getColumnIndex(CallLog.Calls.DURATION)
                        while (c.moveToNext() && rows.size < 20) {
                            val num = if (numIdx >= 0) c.getString(numIdx).orEmpty() else "?"
                            val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                            val type = when (if (typeIdx >= 0) c.getInt(typeIdx) else 0) {
                                CallLog.Calls.INCOMING_TYPE -> "IN"
                                CallLog.Calls.OUTGOING_TYPE -> "OUT"
                                CallLog.Calls.MISSED_TYPE -> "MISSED"
                                else -> "OTHER"
                            }
                            val ts = if (dateIdx >= 0) dateFmt.format(Date(c.getLong(dateIdx))) else ""
                            val dur = if (durIdx >= 0) c.getLong(durIdx) else 0L
                            val label = if (name.isNotBlank()) "$name ($num)" else num
                            rows.add("[$type $ts ${dur}s] $label")
                        }
                    }
                }.onFailure { err ->
                    return true to "CallLog query failed: ${err.message}"
                }
                false to if (rows.isEmpty()) "CALL_LOG: 0 entries." else rows.joinToString("\n")
            }

            "dial", "call" -> {
                val target = (recipient ?: query).orEmpty().trim()
                if (target.isEmpty()) return true to "Provide recipient phone number to $op."
                val action = if (op == "call" && hasPerm(Manifest.permission.CALL_PHONE)) {
                    Intent.ACTION_CALL
                } else {
                    Intent.ACTION_DIAL
                }
                val intent = Intent(action, Uri.parse("tel:${Uri.encode(target)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return runCatching {
                    appContext.startActivity(intent)
                    false to "Launched $action for $target"
                }.getOrElse { err ->
                    true to "Dial/Call failed: ${err.message}"
                }
            }

            else -> true to "Unknown calls op '$op'. Use: read|dial|call."
        }
    }

    private fun handleCalendar(
        op: String,
        query: String?,
        title: String?,
        body: String?,
        startEpochMs: Long?,
        endEpochMs: Long?
    ): Pair<Boolean, String> {
        return when (op) {
            "read", "list", "search" -> {
                if (!hasPerm(Manifest.permission.READ_CALENDAR)) {
                    return true to "PERMISSION_REQUIRED: READ_CALENDAR not granted."
                }
                val now = System.currentTimeMillis()
                val windowStart = startEpochMs ?: now
                val windowEnd = endEpochMs ?: (windowStart + 7L * 24L * 3600L * 1000L)
                val clean = query.orEmpty().trim()
                val sel = StringBuilder(
                    "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?"
                )
                val args = mutableListOf(windowStart.toString(), windowEnd.toString())
                if (clean.isNotEmpty()) {
                    sel.append(" AND (${CalendarContract.Events.TITLE} LIKE ? OR ${CalendarContract.Events.DESCRIPTION} LIKE ?)")
                    args.add("%$clean%")
                    args.add("%$clean%")
                }

                val events = mutableListOf<String>()
                runCatching {
                    appContext.contentResolver.query(
                        CalendarContract.Events.CONTENT_URI,
                        arrayOf(
                            CalendarContract.Events._ID,
                            CalendarContract.Events.TITLE,
                            CalendarContract.Events.DTSTART,
                            CalendarContract.Events.DTEND,
                            CalendarContract.Events.EVENT_LOCATION
                        ),
                        sel.toString(),
                        args.toTypedArray(),
                        "${CalendarContract.Events.DTSTART} ASC"
                    )?.use { c ->
                        val titleIdx = c.getColumnIndex(CalendarContract.Events.TITLE)
                        val startIdx = c.getColumnIndex(CalendarContract.Events.DTSTART)
                        val endIdx = c.getColumnIndex(CalendarContract.Events.DTEND)
                        val locIdx = c.getColumnIndex(CalendarContract.Events.EVENT_LOCATION)
                        while (c.moveToNext() && events.size < 20) {
                            val t = if (titleIdx >= 0) c.getString(titleIdx).orEmpty() else "(untitled)"
                            val s = if (startIdx >= 0) dateFmt.format(Date(c.getLong(startIdx))) else ""
                            val e = if (endIdx >= 0) dateFmt.format(Date(c.getLong(endIdx))) else ""
                            val loc = if (locIdx >= 0) c.getString(locIdx).orEmpty() else ""
                            val locTag = if (loc.isNotBlank()) " @ $loc" else ""
                            events.add("[$s -> $e] $t$locTag")
                        }
                    }
                }.onFailure { err ->
                    return true to "Calendar read failed: ${err.message}"
                }
                false to if (events.isEmpty()) "CALENDAR: 0 events in range." else events.joinToString("\n")
            }

            "create" -> {
                if (!hasPerm(Manifest.permission.WRITE_CALENDAR) || !hasPerm(Manifest.permission.READ_CALENDAR)) {
                    return true to "PERMISSION_REQUIRED: READ_CALENDAR + WRITE_CALENDAR required."
                }
                val eventTitle = title.orEmpty().trim()
                if (eventTitle.isEmpty()) return true to "calendar create requires title."
                val startMs = startEpochMs ?: (System.currentTimeMillis() + 3600_000L)
                val endMs = endEpochMs ?: (startMs + 3600_000L)

                val calendarId = findPrimaryCalendarId()
                    ?: return true to "No writable local/primary calendar account found."

                val values = ContentValues().apply {
                    put(CalendarContract.Events.DTSTART, startMs)
                    put(CalendarContract.Events.DTEND, endMs)
                    put(CalendarContract.Events.TITLE, eventTitle)
                    put(CalendarContract.Events.DESCRIPTION, body.orEmpty())
                    put(CalendarContract.Events.CALENDAR_ID, calendarId)
                    put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                }
                return runCatching {
                    val uri = appContext.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                    false to "Calendar event created: $eventTitle (${dateFmt.format(Date(startMs))}) uri=$uri"
                }.getOrElse { err ->
                    true to "Calendar insert failed: ${err.message}"
                }
            }

            else -> true to "Unknown calendar op '$op'. Use: read|create."
        }
    }

    private fun findPrimaryCalendarId(): Long? {
        appContext.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY),
            "${CalendarContract.Calendars.VISIBLE} = 1",
            null,
            null
        )?.use { c ->
            var fallbackId: Long? = null
            val idIdx = c.getColumnIndex(CalendarContract.Calendars._ID)
            val primIdx = c.getColumnIndex(CalendarContract.Calendars.IS_PRIMARY)
            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                if (fallbackId == null) fallbackId = id
                if (primIdx >= 0 && c.getInt(primIdx) == 1) return id
            }
            return fallbackId
        }
        return null
    }
}
