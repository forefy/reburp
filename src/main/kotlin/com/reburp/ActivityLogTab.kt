package com.reburp

import burp.api.montoya.MontoyaApi
import burp.api.montoya.http.HttpService
import burp.api.montoya.http.message.requests.HttpRequest
import burp.api.montoya.http.message.responses.HttpResponse
import burp.api.montoya.persistence.PersistedList
import burp.api.montoya.ui.editor.EditorOptions
import burp.api.montoya.ui.editor.HttpRequestEditor
import burp.api.montoya.ui.editor.HttpResponseEditor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.*
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.event.DocumentListener
import javax.swing.event.ListSelectionEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

data class LogEntry(
    val id: Int,
    val timestamp: String,
    val method: String,
    val path: String,
    val status: Int,
    val durationMs: Long,
    val requestHeaders: String,
    val requestBody: String,
    val responseBody: String,
    var notes: String = "",
    val sessionId: String? = null,
    /** Target host this call drove Burp to reach, blank when the call had no target. */
    val host: String = "",
    /** Absolute target URL, used for scope checks. Null when there is no target. */
    val targetUrl: String? = null,
    /** Method, path and status of the reburp API call itself, when the row displays the target's instead. */
    val apiMethod: String? = null,
    val apiPath: String? = null,
    val apiStatus: Int? = null,
)

private class LogTableModel : AbstractTableModel() {
    private val cols    = arrayOf("#", "Time", "Method", "Status", "ms", "Host", "Path", "Regex Matches")
    private val entries = mutableListOf<LogEntry>()

    fun add(entry: LogEntry) {
        entries.add(entry)
        fireTableRowsInserted(entries.size - 1, entries.size - 1)
    }

    fun clear() {
        val size = entries.size
        entries.clear()
        if (size > 0) fireTableRowsDeleted(0, size - 1)
    }

    fun getEntry(row: Int): LogEntry = entries[row]

    override fun getRowCount()                         = entries.size
    override fun getColumnCount()                      = cols.size
    override fun getColumnName(col: Int)               = cols[col]
    override fun isCellEditable(row: Int, col: Int)    = false
    override fun getValueAt(row: Int, col: Int): Any {
        val e = entries[row]
        return when (col) {
            0 -> e.id
            1 -> e.timestamp
            2 -> e.method
            3 -> if (e.status == 0) "" else e.status.toString()
            4 -> e.durationMs
            5 -> e.host
            6 -> e.path
            7 -> e.notes
            else -> ""
        }
    }

    override fun getColumnClass(col: Int): Class<*> = when (col) {
        0, 4 -> Integer::class.java
        else -> String::class.java
    }
}

// ─── Main tab ─────────────────────────────────────────────────────────────────

class ActivityLogTab(private val api: MontoyaApi) {

    private val tableModel     = LogTableModel()
    private val table          = JTable(tableModel)
    private val sorter         = TableRowSorter(tableModel)
    private val counter        = AtomicInteger(0)
    private val fmt            = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private val requestEditor:        HttpRequestEditor  = api.userInterface().createHttpRequestEditor(EditorOptions.READ_ONLY)
    private val nestedRequestEditor:  HttpRequestEditor  = api.userInterface().createHttpRequestEditor(EditorOptions.READ_ONLY)
    private val responseEditor:       HttpResponseEditor = api.userInterface().createHttpResponseEditor(EditorOptions.READ_ONLY)
    private val nestedResponseEditor: HttpResponseEditor = api.userInterface().createHttpResponseEditor(EditorOptions.READ_ONLY)
    private val requestTabs  = JTabbedPane()
    private val responseTabs = JTabbedPane()

    // ── filter controls ───────────────────────────────────────────────────────
    private val filterField   = JTextField(20)
    private val filterTarget  = JComboBox(FilterTarget.entries.map { it.label }.toTypedArray())
    private val filterBodies  = JCheckBox("Bodies")
    private val filterInScope = JCheckBox("In scope only")

    /** isInScope() hits Burp's config, so memoise it per URL for the duration of a filter. */
    private val scopeCache = HashMap<String, Boolean>()

    val panel = JPanel(BorderLayout())

    private val persistedLog: PersistedList<String> by lazy {
        val ext = api.persistence().extensionData()
        ext.getStringList("activity_log") ?: PersistedList.persistedStringList().also {
            ext.setStringList("activity_log", it)
        }
    }

    init {
        setupTable()

        // Restore entries persisted from previous sessions. This runs on Burp's extension-loading
        // thread, so it must stay cheap: rows persisted before bodies were capped can each carry
        // a multi-megabyte API response, and parsing a few hundred of those on a busy heap kept
        // Burp stuck in "loading" for minutes. Oversized rows are dropped, not parsed.
        runCatching {
            val oversized = ArrayList<Int>()
            persistedLog.forEachIndexed { i, json ->
                if (json.length > MAX_PERSISTED_ROW_CHARS) { oversized += i; return@forEachIndexed }
                runCatching { tableModel.add(entryFromJson(json)) }.getOrNull()
            }
            for (i in oversized.asReversed()) runCatching { persistedLog.removeAt(i) }
            if (oversized.isNotEmpty()) {
                api.logging().logToOutput("reburp: dropped ${oversized.size} oversized activity log rows persisted by an earlier build")
            }
            if (tableModel.rowCount > 0) counter.set(tableModel.rowCount)
        }

        requestTabs.addTab("API Request",    requestEditor.uiComponent())
        requestTabs.addTab("Target Request", nestedRequestEditor.uiComponent())

        responseTabs.addTab("API Response",    responseEditor.uiComponent())
        responseTabs.addTab("Target Response", nestedResponseEditor.uiComponent())

        val detailSplit = JSplitPane(
            JSplitPane.HORIZONTAL_SPLIT,
            requestTabs,
            responseTabs,
        )
        detailSplit.resizeWeight      = 0.5
        detailSplit.isContinuousLayout = true

        val mainSplit = JSplitPane(JSplitPane.VERTICAL_SPLIT, JScrollPane(table), detailSplit)
        mainSplit.resizeWeight      = 0.4
        mainSplit.isContinuousLayout = true

        panel.add(buildToolbar(), BorderLayout.NORTH)
        panel.add(mainSplit, BorderLayout.CENTER)
        api.userInterface().applyThemeToComponent(panel)
    }

    // ── table setup ───────────────────────────────────────────────────────────

    private fun setupTable() {
        table.font           = Font("Monospaced", Font.PLAIN, 12)
        table.rowHeight      = 22
        table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        table.rowSorter      = sorter
        table.tableHeader.reorderingAllowed = true
        table.showHorizontalLines = false
        table.intercellSpacing    = Dimension(0, 1)

        // Default sort: # descending (newest first)
        sorter.sortKeys = listOf(RowSorter.SortKey(0, SortOrder.DESCENDING))

        val cm = table.columnModel
        cm.getColumn(0).preferredWidth = 42   // #
        cm.getColumn(1).preferredWidth = 90   // Time
        cm.getColumn(2).preferredWidth = 68   // Method
        cm.getColumn(3).preferredWidth = 110  // Status
        cm.getColumn(4).preferredWidth = 58   // ms
        cm.getColumn(5).preferredWidth = 170  // Host
        cm.getColumn(6).preferredWidth = 330  // Path
        cm.getColumn(7).preferredWidth = 160  // Notes

        // Method renderer - colored badges
        val methodRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                tbl: JTable, value: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
            ): Component {
                super.getTableCellRendererComponent(tbl, value, sel, foc, row, col)
                horizontalAlignment = SwingConstants.CENTER
                font = Font("Monospaced", Font.BOLD, 11)
                if (!sel) foreground = when (value?.toString()) {
                    "GET"     -> Color(100, 180, 255)
                    "POST"    -> Color(255, 165, 70)
                    "PUT"     -> Color(160, 220, 100)
                    "PATCH"   -> Color(200, 150, 255)
                    "DELETE"  -> Color(255, 100, 100)
                    "HEAD", "OPTIONS" -> Color(160, 160, 160)
                    else      -> tbl.foreground
                } else foreground = tbl.selectionForeground
                return this
            }
        }
        cm.getColumn(2).cellRenderer = methodRenderer

        // Status renderer - full text, colored
        val statusRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                tbl: JTable, value: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
            ): Component {
                val modelRow = tbl.convertRowIndexToModel(row)
                val code = tableModel.getEntry(modelRow).status
                val label = when (code) {
                    0    -> ""
                    200  -> "200 OK"; 201 -> "201 Created"; 204 -> "204 No Content"
                    301  -> "301 Moved"; 302 -> "302 Found"; 304 -> "304 Not Modified"
                    400  -> "400 Bad Request"; 401 -> "401 Unauthorized"; 403 -> "403 Forbidden"
                    404  -> "404 Not Found"; 405 -> "405 Method Not Allowed"
                    422  -> "422 Unprocessable"; 429 -> "429 Too Many Requests"
                    500  -> "500 Internal Error"; 502 -> "502 Bad Gateway"; 503 -> "503 Unavailable"
                    else -> code.toString()
                }
                super.getTableCellRendererComponent(tbl, label, sel, foc, row, col)
                if (!sel) foreground = when (code) {
                    in 200..299 -> Color(70, 190, 90)
                    in 300..399 -> Color(100, 180, 220)
                    in 400..499 -> Color(230, 140, 40)
                    in 500..599 -> Color(220, 65, 65)
                    else        -> tbl.foreground
                } else foreground = tbl.selectionForeground
                return this
            }
        }
        cm.getColumn(3).cellRenderer = statusRenderer

        // ms renderer - right-aligned with unit suffix, slow=orange/red
        val msRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                tbl: JTable, value: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
            ): Component {
                val ms = when (value) { is Long -> value; is Int -> value.toLong(); is Number -> value.toLong(); else -> 0L }
                super.getTableCellRendererComponent(tbl, "${ms}ms", sel, foc, row, col)
                horizontalAlignment = SwingConstants.RIGHT
                if (!sel) foreground = when {
                    ms > 3000L -> Color(220, 65, 65)
                    ms > 1000L -> Color(230, 140, 40)
                    else       -> tbl.foreground
                } else foreground = tbl.selectionForeground
                return this
            }
        }
        cm.getColumn(4).cellRenderer = msRenderer

        // Regex Matches column - auto-generated, read-only, italic when empty
        val notesRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                tbl: JTable, value: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
            ): Component {
                val text = value?.toString() ?: ""
                super.getTableCellRendererComponent(tbl, text, sel, foc, row, col)
                font = if (text.isBlank()) Font(tbl.font.name, Font.ITALIC, tbl.font.size)
                       else tbl.font
                if (!sel && text.isBlank()) foreground = Color(100, 100, 100)
                return this
            }
        }
        cm.getColumn(7).cellRenderer = notesRenderer

        table.selectionModel.addListSelectionListener { e: ListSelectionEvent ->
            if (!e.valueIsAdjusting && table.selectedRow >= 0) {
                val modelRow = table.convertRowIndexToModel(table.selectedRow)
                SwingUtilities.invokeLater { showEntry(tableModel.getEntry(modelRow)) }
            }
        }

        val popup = JPopupMenu()
        val sendToRepeater  = JMenuItem("Send Target Request to Repeater")
        val sendToIntruder  = JMenuItem("Send Target Request to Intruder")
        popup.add(sendToRepeater)
        popup.add(sendToIntruder)

        sendToRepeater.addActionListener {
            selectedNestedRequest()?.let { api.repeater().sendToRepeater(it.first, it.second) }
        }
        sendToIntruder.addActionListener {
            selectedNestedRequest()?.let { api.intruder().sendToIntruder(it.first, it.second) }
        }

        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent)  = maybeShowPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)
            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row >= 0) {
                    table.setRowSelectionInterval(row, row)
                    val modelRow = table.convertRowIndexToModel(row)
                    val entry = tableModel.getEntry(modelRow)
                    val hasRequest = extractNestedRequest(entry.responseBody) != null
                        || extractNestedRequest(entry.requestBody) != null
                    sendToRepeater.isEnabled = hasRequest
                    sendToIntruder.isEnabled = hasRequest
                    popup.show(e.component, e.x, e.y)
                }
            }
        })
    }

    private fun selectedNestedRequest(): Pair<HttpRequest, String>? {
        val row = table.selectedRow.takeIf { it >= 0 } ?: return null
        val entry = tableModel.getEntry(table.convertRowIndexToModel(row))
        // Same preference as showEntry(): the raw request Burp sent, else the reconstruction
        val rawRequest = extractNestedRequest(entry.responseBody)
            ?: extractNestedRequest(entry.requestBody)
            ?: return null
        val service = serviceFor(entry, rawRequest) ?: return null
        return Pair(HttpRequest.httpRequest(service, rawRequest), entry.path)
    }

    // ── target resolution ─────────────────────────────────────────────────────

    /** Service a logged call drove Burp to reach, resolved from the bodies alone. */
    private fun serviceOf(requestBody: String, responseBody: String): HttpService? =
        serviceFromJson(requestBody)
            ?: serviceFromJson(responseBody)
            ?: (extractNestedRequest(responseBody) ?: extractNestedRequest(requestBody))
                ?.let { serviceFromHostHeader(it, defaultHttps = true) }

    /** Absolute URL for a scope check. The default port is left off so it matches Burp's form. */
    private fun urlOf(service: HttpService, path: String): String {
        val scheme      = if (service.secure()) "https" else "http"
        val defaultPort = if (service.secure()) 443 else 80
        val authority   = if (service.port() == defaultPort) service.host()
                          else "${service.host()}:${service.port()}"
        val tail        = path.ifBlank { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        return "$scheme://$authority$tail"
    }

    // ── service resolution ────────────────────────────────────────────────────
    //
    // Requests handed to an editor must carry an HttpService, otherwise Burp's own
    // message-editor menu ("Send to Repeater", "Scan", ...) has no target and
    // Repeater prompts for host/port.

    /** Target service of a logged call: from its JSON fields, else its Host header. */
    private fun serviceFor(entry: LogEntry, rawRequest: String?): HttpService? =
        serviceFromJson(entry.requestBody)
            ?: serviceFromJson(entry.responseBody)
            ?: rawRequest?.let { serviceFromHostHeader(it, defaultHttps = true) }

    /** host/port/use_https as carried by the API bodies, incl. target_*, service_* and nested objects. */
    private fun serviceFromJson(body: String): HttpService? {
        if (body.isBlank()) return null
        return try {
            val root = Json.parseToJsonElement(body) as? JsonObject ?: return null
            val objects = listOfNotNull(root, root["request"] as? JsonObject, root["auth"] as? JsonObject)
            for (obj in objects) {
                for (prefix in listOf("", "target_", "service_")) {
                    val host = (obj["${prefix}host"] as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { it.isNotBlank() } ?: continue
                    val https = (obj["${prefix}use_https"] as? JsonPrimitive)?.booleanOrNull ?: true
                    val port  = (obj["${prefix}port"] as? JsonPrimitive)?.intOrNull
                        ?: if (https) 443 else 80
                    return HttpService.httpService(host, port, https)
                }
            }
            null
        } catch (_: Exception) { null }
    }

    /** Fallback: derive the service from the request's own Host header. */
    private fun serviceFromHostHeader(raw: String, defaultHttps: Boolean): HttpService? {
        val headers = raw.split(Regex("\\r?\\n\\r?\\n"), limit = 2)[0]
        val value = Regex("(?im)^Host:[ \\t]*(\\S+)[ \\t]*$").find(headers)?.groupValues?.get(1) ?: return null
        val colon = value.lastIndexOf(':')
        val port  = if (colon > 0) value.substring(colon + 1).toIntOrNull() else null
        val host  = if (port != null) value.substring(0, colon) else value
        val https = when (port) { 80 -> false; 443 -> true; else -> defaultHttps }
        return runCatching {
            HttpService.httpService(host, port ?: if (https) 443 else 80, https)
        }.getOrNull()
    }

    // ── export ────────────────────────────────────────────────────────────────

    /** Columns in the order the table shows them, with the session id appended. */
    private fun exportColumns(): List<LogColumn> =
        (0 until table.columnModel.columnCount)
            .mapNotNull { view -> LogColumn.entries.firstOrNull { it.title == table.getColumnName(view) } } +
            LogColumn.SESSION

    /**
     * Rows the table currently shows: the active filter, in the active sort order.
     *
     * The reburp API call and its reply are the extension talking to itself, so they are
     * left out unless asked for: a report about the target reads better without them.
     */
    private fun exportRows(includeApiMessages: Boolean): List<ExportRow> =
        (0 until table.rowCount).map { view ->
            val entry = tableModel.getEntry(table.convertRowIndexToModel(view))
            ExportRow(
                entry          = entry,
                apiRequest     = if (includeApiMessages) apiRequestText(entry) else null,
                apiResponse    = if (includeApiMessages) rawApiResponse(entry) else null,
                targetRequest  = extractNestedRequest(entry.responseBody)
                    ?: extractNestedRequest(entry.requestBody),
                targetResponse = extractNestedResponse(entry.responseBody),
            )
        }

    private fun exportLog() {
        if (table.rowCount == 0) {
            JOptionPane.showMessageDialog(
                panel, "Nothing to export: no rows are visible.", "Export",
                JOptionPane.INFORMATION_MESSAGE,
            )
            return
        }

        val rowCount = table.rowCount
        val includeApi = JCheckBox("Include reburp API request/response")
        includeApi.toolTipText =
            "The extension's own call and reply. Off by default so the report covers target traffic only."
        val options = JPanel()
        options.layout = BoxLayout(options, BoxLayout.Y_AXIS)
        options.border = EmptyBorder(4, 10, 4, 4)
        options.add(JLabel("HTML report contents"))
        options.add(Box.createVerticalStrut(4))
        options.add(includeApi)
        options.add(Box.createVerticalStrut(8))
        options.add(JLabel("Exports contain any cookies and tokens in the logged traffic."))

        val stamp    = LocalDateTime.now().format(EXPORT_STAMP_FMT)
        val htmlFilt = FileNameExtensionFilter("HTML report (*.html)", "html", "htm")
        val csvFilt  = FileNameExtensionFilter("CSV spreadsheet (*.csv)", "csv")

        val chooser = JFileChooser()
        chooser.dialogTitle = "Export $rowCount log row${if (rowCount == 1) "" else "s"}"
        chooser.accessory = options
        chooser.isAcceptAllFileFilterUsed = false
        chooser.addChoosableFileFilter(htmlFilt)
        chooser.addChoosableFileFilter(csvFilt)
        chooser.fileFilter   = htmlFilt
        chooser.selectedFile = File("reburp-log-$stamp.html")
        // Keep the suggested name in step with the chosen format.
        chooser.addPropertyChangeListener(JFileChooser.FILE_FILTER_CHANGED_PROPERTY) {
            val csv = chooser.fileFilter == csvFilt
            chooser.selectedFile = File("reburp-log-$stamp.${if (csv) "csv" else "html"}")
            // CSV carries the table columns only, so the message option does not apply.
            includeApi.isEnabled = !csv
        }
        if (chooser.showSaveDialog(panel) != JFileChooser.APPROVE_OPTION) return

        val asCsv = chooser.fileFilter == csvFilt
        var file  = chooser.selectedFile
        val ext   = file.name.substringAfterLast('.', "").lowercase()
        if (if (asCsv) ext != "csv" else ext != "html" && ext != "htm") {
            file = File(file.parentFile, "${file.name}.${if (asCsv) "csv" else "html"}")
        }
        if (file.exists()) {
            val answer = JOptionPane.showConfirmDialog(
                panel, "${file.name} already exists. Overwrite it?", "Export",
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
            )
            if (answer != JOptionPane.YES_OPTION) return
        }

        val columns = exportColumns()
        val rows    = exportRows(includeApiMessages = includeApi.isSelected && !asCsv)
        val text    = if (asCsv) exportCsv(rows, columns)
                      else exportHtml(rows, columns, LocalDateTime.now().format(EXPORT_SHOWN_FMT))
        runCatching { file.writeText(text) }
            .onSuccess {
                api.logging().logToOutput("reburp: exported $rowCount log rows to ${file.absolutePath}")
            }
            .onFailure {
                JOptionPane.showMessageDialog(
                    panel, "Export failed: ${it.message}", "Export", JOptionPane.ERROR_MESSAGE,
                )
            }
    }

    // ── layout helpers ────────────────────────────────────────────────────────

    private fun labeledPane(title: String, comp: Component): JPanel {
        val hdr = JLabel("  $title")
        hdr.font   = Font(hdr.font.name, Font.BOLD, 12)
        hdr.border = EmptyBorder(4, 4, 3, 4)
        return JPanel(BorderLayout()).also {
            it.add(hdr, BorderLayout.NORTH)
            it.add(comp, BorderLayout.CENTER)
        }
    }

    // ── toolbar ───────────────────────────────────────────────────────────────

    private fun buildToolbar(): JPanel {
        val countLbl = JLabel("${tableModel.rowCount} calls")
        tableModel.addTableModelListener { countLbl.text = "${tableModel.rowCount} calls" }

        // Matching is literal and case insensitive: hosts are full of dots, and a dot that
        // quietly means "any character" makes a host filter look like it works when it does not.
        filterField.toolTipText = "Case insensitive substring match against the selected fields"
        filterField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent)  = applyFilter()
            override fun removeUpdate(e: DocumentEvent)  = applyFilter()
            override fun changedUpdate(e: DocumentEvent) = applyFilter()
        })

        filterTarget.toolTipText =
            "Which fields the text is matched against. Narrow this to stop a number matching a row id or a duration."
        filterTarget.addActionListener { applyFilter() }

        filterBodies.toolTipText =
            "Also search the raw request and response text, not just the columns. Slower on a long log."
        filterBodies.addActionListener { applyFilter() }

        filterInScope.toolTipText =
            "Show only calls whose target URL is in Burp's configured scope. Re-checked each time the filter changes."
        filterInScope.addActionListener {
            applyFilter()
        }

        val clearFilterBtn = JButton("x").also { b ->
            b.toolTipText = "Clear filter"
            b.margin      = Insets(0, 4, 0, 4)
            b.addActionListener { filterField.text = "" }
        }

        val exportBtn = JButton("Export")
        exportBtn.toolTipText = "Save the visible rows as an HTML report or a CSV file"
        exportBtn.addActionListener { exportLog() }

        val clearLogBtn = JButton("Clear log")
        clearLogBtn.addActionListener {
            SwingUtilities.invokeLater {
                tableModel.clear()
                requestEditor.setRequest(HttpRequest.httpRequest())
                nestedRequestEditor.setRequest(HttpRequest.httpRequest())
                responseEditor.setResponse(HttpResponse.httpResponse())
                nestedResponseEditor.setResponse(HttpResponse.httpResponse())
            }
        }

        return JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).also { bar ->
            bar.add(JLabel("reburp API Log"))
            bar.add(JSeparator(SwingConstants.VERTICAL).also { it.preferredSize = Dimension(1, 16) })
            bar.add(countLbl)
            bar.add(JSeparator(SwingConstants.VERTICAL).also { it.preferredSize = Dimension(1, 16) })
            bar.add(JLabel("Filter:"))
            bar.add(filterField)
            bar.add(clearFilterBtn)
            bar.add(filterTarget)
            bar.add(filterBodies)
            bar.add(JSeparator(SwingConstants.VERTICAL).also { it.preferredSize = Dimension(1, 16) })
            bar.add(filterInScope)
            bar.add(Box.createHorizontalStrut(8))
            bar.add(exportBtn)
            bar.add(clearLogBtn)
        }
    }

    /** Text matching lives in ActivityLogFilter.kt; scope is checked here, against Burp. */
    private fun applyFilter() {
        val needle     = filterField.text
        val target     = FilterTarget.entries[filterTarget.selectedIndex.coerceIn(0, FilterTarget.entries.lastIndex)]
        val bodies     = filterBodies.isSelected
        val scopeOnly  = filterInScope.isSelected
        scopeCache.clear()

        if (needle.isBlank() && !scopeOnly) {
            sorter.rowFilter = null
            return
        }

        sorter.rowFilter = object : RowFilter<LogTableModel, Int>() {
            override fun include(entry: Entry<out LogTableModel, out Int>): Boolean {
                val row = tableModel.getEntry(entry.identifier)
                if (scopeOnly && !isInScope(row)) return false
                if (needle.isBlank()) return true
                return matchesFilter(row, needle, target, bodies)
            }
        }
    }

    private fun isInScope(e: LogEntry): Boolean {
        val url = e.targetUrl ?: return false
        return scopeCache.getOrPut(url) {
            runCatching { api.scope().isInScope(url) }.getOrDefault(false)
        }
    }

    // ── entry renderer ────────────────────────────────────────────────────────

    /** The reburp API reply, rendered as a raw HTTP response. */
    private fun rawApiResponse(entry: LogEntry): String = buildString {
        append("HTTP/1.1 ${statusLine(entry.apiStatus ?: entry.status)}\r\n")
        if (entry.responseBody.isNotBlank()) {
            val body = entry.responseBody.trim()
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${body.toByteArray().size}\r\n")
            append("\r\n")
            append(body)
        } else {
            append("\r\n")
        }
    }

    private fun showEntry(entry: LogEntry) {
        val rawReq  = apiRequestText(entry)
        val rawResp = rawApiResponse(entry)

        val apiService = serviceFromHostHeader(rawReq, defaultHttps = false)
        requestEditor.setRequest(
            if (apiService != null) HttpRequest.httpRequest(apiService, rawReq)
            else HttpRequest.httpRequest(rawReq)
        )
        responseEditor.setResponse(HttpResponse.httpResponse(rawResp))

        // Prefer the actual raw request Burp sent (in responseBody["request"]),
        // fall back to reconstructing from structured fields in requestBody.
        val nested = extractNestedRequest(entry.responseBody)
            ?: extractNestedRequest(entry.requestBody)
        nestedRequestEditor.setRequest(
            if (nested == null) HttpRequest.httpRequest()
            else serviceFor(entry, nested)?.let { HttpRequest.httpRequest(it, nested) }
                ?: HttpRequest.httpRequest(nested)
        )

        // Decode nested HTTP response from the response body (e.g. /api/http/send "response" field)
        val nestedResp = extractNestedResponse(entry.responseBody)
        nestedResponseEditor.setResponse(
            if (nestedResp != null) HttpResponse.httpResponse(nestedResp)
            else HttpResponse.httpResponse()
        )

        // Auto-switch both tab panes: prefer target view when nested content exists
        requestTabs.selectedIndex  = if (nested != null) 1 else 0
        responseTabs.selectedIndex = if (nestedResp != null) 1 else 0
    }

    private fun extractNestedRequest(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val obj = Json.parseToJsonElement(body).jsonObject
            // Raw format: request string already present
            obj["request"]?.jsonPrimitive?.content
                ?: obj["requests"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content
                // Structured format: reconstruct from method + path + headers + body
                ?: run {
                    val method  = obj["method"]?.jsonPrimitive?.contentOrNull ?: return@run null
                    val path    = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@run null
                    val host    = obj["host"]?.jsonPrimitive?.contentOrNull ?: return@run null
                    val headers = obj["headers"]?.jsonObject?.entries
                        ?.joinToString("") { (k, v) -> "$k: ${v.jsonPrimitive.content}\r\n" } ?: ""
                    val bodyStr = when (val b = obj["body"]) {
                        null           -> null
                        is JsonPrimitive -> b.contentOrNull
                        else            -> b.toString()
                    }
                    val contentHeaders = if (bodyStr != null)
                        "Content-Type: application/json\r\nContent-Length: ${bodyStr.toByteArray().size}\r\n"
                    else ""
                    "$method $path HTTP/1.1\r\nHost: $host\r\n$headers$contentHeaders\r\n${bodyStr ?: ""}"
                }
        } catch (_: Exception) { null }
    }

    private fun extractNestedResponse(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val obj = Json.parseToJsonElement(body).jsonObject
            obj["response"]?.jsonPrimitive?.content
        } catch (_: Exception) { null }
    }

    private fun statusLine(code: Int) = when (code) {
        0   -> "000 (no response)"
        200 -> "200 OK";       201 -> "201 Created";  204 -> "204 No Content"
        400 -> "400 Bad Request"; 401 -> "401 Unauthorized"; 403 -> "403 Forbidden"
        404 -> "404 Not Found"; 405 -> "405 Method Not Allowed"; 422 -> "422 Unprocessable Entity"
        500 -> "500 Internal Server Error"; 503 -> "503 Service Unavailable"
        else -> "$code"
    }

    // ── public API ────────────────────────────────────────────────────────────

    // ── Regex matches - see RegexMatches.kt ───────────────────────────────────

    fun log(
        method: String, path: String, status: Int, durationMs: Long,
        requestHeaders: String, requestBody: String, responseBody: String,
        sessionId: String? = null,
        forcedNotes: String? = null,
        target: HttpService? = null,
    ) {
        // For /api/http/send* endpoints, surface the target request details
        // instead of the reburp API call itself (which is always POST 200).
        val (displayMethod, displayPath, displayStatus, displayNotes) = run {
            // forcedNotes bypasses analyzeEntry entirely - used for PoC-labeled multi-step attacks
            if (forcedNotes != null) return@run arrayOf(method, path, status, forcedNotes)
            val resp = try { Json.parseToJsonElement(responseBody).jsonObject } catch (_: Exception) { null }
            val targetStatus  = resp?.get("status")?.jsonPrimitive?.intOrNull
            val targetNotes   = resp?.get("regex_matches")?.jsonPrimitive?.contentOrNull
            if (targetStatus != null) {
                val req = try { Json.parseToJsonElement(requestBody).jsonObject } catch (_: Exception) { null }
                val tMethod = req?.get("method")?.jsonPrimitive?.contentOrNull ?: method
                val tPath   = req?.get("path")?.jsonPrimitive?.contentOrNull   ?: path
                arrayOf(tMethod, tPath, targetStatus, targetNotes ?: "")
            } else {
                arrayOf(method, path, status, analyzeEntry(method, path, status, requestBody, responseBody))
            }
        }
        val service = target ?: serviceOf(requestBody, responseBody)
        val entry = LogEntry(
            id             = counter.incrementAndGet(),
            timestamp      = LocalTime.now().format(fmt),
            method         = displayMethod as String,
            path           = displayPath   as String,
            status         = displayStatus as Int,
            durationMs     = durationMs,
            requestHeaders = requestHeaders,
            requestBody    = capBody(requestBody),
            responseBody   = capBody(responseBody),
            notes          = displayNotes  as String,
            sessionId      = sessionId,
            host           = service?.host() ?: "",
            targetUrl      = service?.let { urlOf(it, displayPath as String) },
            apiMethod      = method.takeIf { it != displayMethod },
            apiPath        = path.takeIf { it != displayPath },
            apiStatus      = status.takeIf { it != displayStatus },
        )
        SwingUtilities.invokeLater {
            tableModel.add(entry)
            if (table.selectedRow < 0) {
                val last    = tableModel.rowCount - 1
                val viewRow = table.convertRowIndexToView(last)
                if (viewRow >= 0) table.scrollRectToVisible(table.getCellRect(viewRow, 0, true))
            }
        }
        // Persist to extensionData - trim oldest entries if over cap
        runCatching {
            persistedLog.add(entryToJson(entry))
            while (persistedLog.size > MAX_PERSISTED_ENTRIES) persistedLog.removeAt(0)
        }
    }

    // ── Persistence helpers ───────────────────────────────────────────────────

    private fun entryToJson(e: LogEntry): String = buildJsonObject {
        put("id",          e.id)
        put("ts",          e.timestamp)
        put("method",      e.method)
        put("path",        e.path)
        put("status",      e.status)
        put("duration_ms", e.durationMs)
        put("req_headers", e.requestHeaders)
        put("req_body",    e.requestBody)
        put("resp_body",   e.responseBody)
        put("notes",       e.notes)
        if (e.sessionId != null) put("session_id", e.sessionId)
        if (e.host.isNotBlank()) put("host", e.host)
        if (e.targetUrl != null) put("target_url", e.targetUrl)
        if (e.apiMethod != null) put("api_method", e.apiMethod)
        if (e.apiPath != null) put("api_path", e.apiPath)
        if (e.apiStatus != null) put("api_status", e.apiStatus)
    }.toString()

    private fun entryFromJson(json: String): LogEntry {
        val o = Json.parseToJsonElement(json).jsonObject
        val reqBody  = o["req_body"]?.jsonPrimitive?.content ?: ""
        val respBody = o["resp_body"]?.jsonPrimitive?.content ?: ""
        val path     = o["path"]!!.jsonPrimitive.content
        // Rows persisted before the Host column existed still carry the bodies, so the
        // target can be recovered rather than left blank.
        val service  = if (o["host"] == null) serviceOf(reqBody, respBody) else null
        return LogEntry(
            id             = o["id"]!!.jsonPrimitive.int,
            timestamp      = o["ts"]!!.jsonPrimitive.content,
            method         = o["method"]!!.jsonPrimitive.content,
            path           = path,
            status         = o["status"]!!.jsonPrimitive.int,
            durationMs     = o["duration_ms"]!!.jsonPrimitive.long,
            requestHeaders = o["req_headers"]?.jsonPrimitive?.content ?: "",
            requestBody    = reqBody,
            responseBody   = respBody,
            notes          = o["notes"]?.jsonPrimitive?.content ?: "",
            sessionId      = o["session_id"]?.jsonPrimitive?.contentOrNull,
            host           = o["host"]?.jsonPrimitive?.contentOrNull ?: service?.host() ?: "",
            targetUrl      = o["target_url"]?.jsonPrimitive?.contentOrNull
                ?: service?.let { urlOf(it, path) },
            apiMethod      = o["api_method"]?.jsonPrimitive?.contentOrNull,
            apiPath        = o["api_path"]?.jsonPrimitive?.contentOrNull,
            apiStatus      = o["api_status"]?.jsonPrimitive?.intOrNull,
        )
    }

    fun allEntries(): List<LogEntry> = (0 until tableModel.rowCount).map { tableModel.getEntry(it) }

    /** Keep the log a record of what was called, not a second copy of every payload. */
    private fun capBody(body: String): String =
        if (body.length <= MAX_BODY_CHARS) body
        else body.substring(0, MAX_BODY_CHARS) + "\n... [reburp log: truncated ${body.length - MAX_BODY_CHARS} more chars]"

    companion object {
        private val EXPORT_STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        private val EXPORT_SHOWN_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private const val MAX_PERSISTED_ENTRIES = 2000
        /** Per-body cap for what the activity log keeps in memory and in the project file. */
        private const val MAX_BODY_CHARS = 256 * 1024
        /** Rows above this were written before the cap existed; parsing them is not worth a hung load. */
        private const val MAX_PERSISTED_ROW_CHARS = 2 * 1024 * 1024
    }
}


