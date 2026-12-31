package app.retro.slingeur

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView

/**
 * Add/remove/edit the saved Slingbox list (connection details and stream
 * parameters of each). No fixed cap on how many -- rows are built and torn down in plain
 * Kotlin (addView/removeView) rather than a RecyclerView, since this is a
 * handful of rows at most, not a long scrolling list.
 */
class SlingboxListActivity : Activity() {

    private lateinit var rowsContainer: LinearLayout

    // Set right before startActivityForResult(ACTION_OPEN_DOCUMENT) and
    // consumed in onActivityResult -- there's only ever one file picker in
    // flight at a time (it's a modal system UI), so a single field is
    // enough to route the result back to the row that asked for it, rather
    // than needing a distinct request code per row.
    private var pendingFileRowId: String? = null

    private class RowViews(
        val id: String,
        val container: View,
        val name: EditText,
        val host: EditText,
        val port: EditText,
        val password: EditText,
        val videoSource: EditText,
        val type: Spinner,
        val remote: Spinner,
        val resolution: Spinner,
        val frameRate: EditText,
        val videoBandwidth: EditText,
        val videoSmoothness: EditText,
        val iframeRate: EditText,
        val audioBitRate: EditText,
        // Toggled opposite each other by the type Spinner's own selection
        // listener -- see addRow() -- rather than shown together, since
        // host/port/password/videoSource mean nothing for a local file and
        // the file picker means nothing for a real box.
        val networkFieldsContainer: LinearLayout,
        val fileRow: LinearLayout,
        val fileLabel: TextView,
        var localFileUri: String?
    )

    private val rows = ArrayList<RowViews>()
    private val remoteNames by lazy { RemoteStore.names(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_slingbox_list)
        rowsContainer = findViewById(R.id.rowsContainer)

        for (box in AppSettings.loadBoxes(this)) addRow(box)

        findViewById<Button>(R.id.addBoxButton).setOnClickListener {
            addRow(
                SlingboxProfile(
                    id = AppSettings.newBoxId(),
                    name = "Slingbox ${rows.size + 1}",
                    host = "",
                    port = 5001,
                    password = "",
                    videoSource = null,
                    slingboxType = "solo_pro_prohd",
                    resolution = 5,
                    frameRate = 30,
                    videoBandwidth = 500,
                    videoSmoothness = 0,
                    iframeRate = 15,
                    audioBitRate = 64
                )
            )
        }

        findViewById<Button>(R.id.saveBoxesButton).setOnClickListener { onSave() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun labeled(labelText: String, row: LinearLayout) {
        val label = TextView(this)
        label.text = labelText
        label.textSize = 12f
        label.setTextColor(0xFF808080.toInt())
        row.addView(label)
    }

    private fun editText(hint: String, inputType: Int, row: LinearLayout): EditText {
        val e = EditText(this)
        e.hint = hint
        e.inputType = inputType
        e.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        row.addView(e)
        return e
    }

    /** Display name for a picked SAF Uri (falls back to its last path segment,
     *  then the raw string, if a content-provider query can't resolve one). */
    private fun fileDisplayName(uriString: String?): String {
        if (uriString.isNullOrEmpty()) return "(no file selected)"
        val uri = try { Uri.parse(uriString) } catch (_: Exception) { return uriString }
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: uriString
    }

    private fun addRow(box: SlingboxProfile) {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        val cardParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        cardParams.topMargin = dp(12)
        card.layoutParams = cardParams
        card.setPadding(dp(8), dp(8), dp(8), dp(8))
        card.setBackgroundColor(0xFFEEEEEE.toInt())

        labeled("Name", card)
        val name = editText("Name", InputType.TYPE_CLASS_TEXT, card)
        name.setText(box.name)

        // host/port/password/videoSource, grouped in their own container so
        // the whole block can be hidden together for the "local file" type
        // (see the type Spinner's own selection listener below).
        val networkFieldsContainer = LinearLayout(this)
        networkFieldsContainer.orientation = LinearLayout.VERTICAL
        card.addView(networkFieldsContainer)

        labeled("Host (Slinger server: full URL also accepted, e.g. http://host:port/urlbase)", networkFieldsContainer)
        val host = editText("Host", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, networkFieldsContainer)
        host.setText(box.host)

        labeled("Port", networkFieldsContainer)
        val port = editText("Port", InputType.TYPE_CLASS_NUMBER, networkFieldsContainer)
        port.setText(box.port.toString())

        labeled("Admin password", networkFieldsContainer)
        val password = editText("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, networkFieldsContainer)
        password.setText(box.password)
        // Typing blind with a TV remote is no fun.
        val showPassword = CheckBox(this)
        showPassword.text = "Show password"
        showPassword.setOnCheckedChangeListener { _, checked ->
            password.transformationMethod = if (checked) null else PasswordTransformationMethod.getInstance()
            password.setSelection(password.text.length)
        }
        networkFieldsContainer.addView(showPassword)

        labeled("Video source (blank = leave as-is)", networkFieldsContainer)
        val videoSource = editText(
            "VideoSource (blank = leave as-is)",
            InputType.TYPE_CLASS_NUMBER, networkFieldsContainer
        )
        videoSource.setText(box.videoSource?.toString() ?: "")

        // Local-file picker, shown instead of the network fields above when
        // the type Spinner (just below) is set to "Play a local file" --
        // see SlingboxType.KEY_LOCAL_FILE.
        val fileRow = LinearLayout(this)
        fileRow.orientation = LinearLayout.HORIZONTAL
        fileRow.visibility = View.GONE
        card.addView(fileRow)
        val chooseFileButton = Button(this)
        chooseFileButton.text = "Choose file..."
        fileRow.addView(chooseFileButton)
        val fileLabel = TextView(this)
        fileLabel.text = fileDisplayName(box.localFileUri)
        fileLabel.setPadding(dp(8), 0, 0, 0)
        fileLabel.gravity = Gravity.CENTER_VERTICAL
        fileRow.addView(fileLabel)

        labeled("Slingbox type", card)
        val type = Spinner(this)
        type.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        type.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, SlingboxType.OPTIONS.map { it.label })
        type.setSelection(SlingboxType.indexOf(box.slingboxType))
        card.addView(type)

        labeled("Remote (see Manage remotes)", card)
        val remote = Spinner(this)
        remote.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        remote.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, listOf(RemotesActivity.DEFAULT_LABEL) + remoteNames
        )
        // -1 + 1 is the default one, also if the box's own no longer exists.
        remote.setSelection(remoteNames.indexOf(box.remoteName) + 1)
        card.addView(remote)

        labeled("Resolution", card)
        val resolution = Spinner(this)
        resolution.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        resolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, SlingboxResolution.OPTIONS.map { it.label })
        resolution.setSelection(SlingboxResolution.indexOf(box.resolution))
        card.addView(resolution)

        labeled("Frame rate (1-60)", card)
        val frameRate = editText("FrameRate", InputType.TYPE_CLASS_NUMBER, card)
        frameRate.setText(box.frameRate.toString())

        labeled("Video bitrate [kbps] (50-8000)", card)
        val videoBandwidth = editText("VideoBandwidth (bitrate)", InputType.TYPE_CLASS_NUMBER, card)
        videoBandwidth.setText(box.videoBandwidth.toString())

        labeled("Video smoothness (0-64; 0=auto)", card)
        val videoSmoothness = editText("VideoSmoothness", InputType.TYPE_CLASS_NUMBER, card)
        videoSmoothness.setText(box.videoSmoothness.toString())

        labeled("Keyframe interval [s] (1-30)", card)
        val iframeRate = editText("IframeRate", InputType.TYPE_CLASS_NUMBER, card)
        iframeRate.setText(box.iframeRate.toString())

        labeled("Audio bitrate (16-96)", card)
        val audioBitRate = editText("AudioBitRate", InputType.TYPE_CLASS_NUMBER, card)
        audioBitRate.setText(box.audioBitRate.toString())

        val removeButton = Button(this)
        removeButton.text = "Remove"
        val removeParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        removeParams.topMargin = dp(8)
        removeParams.gravity = Gravity.END
        removeButton.layoutParams = removeParams
        card.addView(removeButton)

        val rv = RowViews(
            box.id, card, name, host, port, password, videoSource, type, remote,
            resolution, frameRate, videoBandwidth, videoSmoothness, iframeRate, audioBitRate,
            networkFieldsContainer, fileRow, fileLabel, box.localFileUri
        )

        // Swap which of the two blocks above is visible as soon as the type
        // changes, not just at Save -- so picking "Play a local file" shows
        // the file picker right away, same as how the rest of this screen
        // reflects the current selection live.
        fun applyTypeVisibility(position: Int) {
            val isLocalFile = SlingboxType.isLocalFile(SlingboxType.keyAt(position))
            networkFieldsContainer.visibility = if (isLocalFile) View.GONE else View.VISIBLE
            fileRow.visibility = if (isLocalFile) View.VISIBLE else View.GONE
        }
        applyTypeVisibility(type.selectedItemPosition)
        type.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                applyTypeVisibility(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        chooseFileButton.setOnClickListener {
            pendingFileRowId = rv.id
            // Not .apply { type = ... } here -- this scope already has its
            // own local `type` (the Slingbox-type Spinner just above), and
            // shadowing it with Intent's own `type` property inside a
            // receiver lambda, while technically unambiguous to the
            // compiler, reads as a bug waiting to happen.
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = "*/*"
            startActivityForResult(intent, PICK_FILE_REQUEST_CODE)
        }

        removeButton.setOnClickListener {
            rowsContainer.removeView(card)
            rows.remove(rv)
        }

        rows.add(rv)
        rowsContainer.addView(card)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FILE_REQUEST_CODE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val rowId = pendingFileRowId ?: return
        val row = rows.firstOrNull { it.id == rowId } ?: return
        // Persisted so the Uri is still readable in a future app launch, not
        // just for the remainder of this one -- SAF grants are otherwise
        // scoped to the activity invocation that received them.
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        row.localFileUri = uri.toString()
        row.fileLabel.text = fileDisplayName(row.localFileUri)
    }

    private fun onSave() {
        val boxes = rows.map { r ->
            SlingboxProfile(
                id = r.id,
                name = r.name.text.toString().trim().ifEmpty { "Slingbox" },
                host = r.host.text.toString().trim(),
                port = r.port.text.toString().trim().toIntOrNull() ?: 5001,
                password = r.password.text.toString(),
                videoSource = r.videoSource.text.toString().trim().toIntOrNull(),
                slingboxType = SlingboxType.keyAt(r.type.selectedItemPosition),
                resolution = SlingboxResolution.valueAt(r.resolution.selectedItemPosition),
                frameRate = (r.frameRate.text.toString().trim().toIntOrNull() ?: 30).coerceIn(1, 60),
                videoBandwidth = (r.videoBandwidth.text.toString().trim().toIntOrNull() ?: 500).coerceIn(50, 8000),
                videoSmoothness = (r.videoSmoothness.text.toString().trim().toIntOrNull() ?: 0).coerceIn(0, 64),
                iframeRate = (r.iframeRate.text.toString().trim().toIntOrNull() ?: 15).coerceIn(1, 30),
                audioBitRate = (r.audioBitRate.text.toString().trim().toIntOrNull() ?: 64).coerceIn(16, 96),
                localFileUri = r.localFileUri,
                remoteName = remoteNames.getOrNull(r.remote.selectedItemPosition - 1)
            )
        }
        AppSettings.saveBoxes(this, boxes)
        // If the previously-active box was removed, or there never was one,
        // fall back to the first remaining box so there's always a sensible
        // active selection rather than a dangling id pointing at nothing.
        val activeId = AppSettings.activeBoxId(this)
        if (boxes.none { it.id == activeId }) {
            boxes.firstOrNull()?.let { AppSettings.setActiveBoxId(this, it.id) }
        }
        finish()
    }

    companion object {
        private const val PICK_FILE_REQUEST_CODE = 1001
    }
}
