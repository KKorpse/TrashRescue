package com.kkorpse.trashrescue

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/**
 * 极简「回收站恢复」：列出系统回收站里的照片和视频，多选后恢复。
 *
 * Android 11+ 的回收站会保留删除的媒体约 30 天（MediaStore 的 IS_TRASHED）；
 * 扫描「已被覆盖前」的原始数据需要 root + 解密块设备，普通应用做不到。
 */
class MainActivity : Activity() {

    private data class Item(
        val uri: Uri,
        val name: String,
        val isVideo: Boolean
    )

    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var selectAll: Button
    private lateinit var restore: Button

    private val items = ArrayList<Item>()
    private val selected = LinkedHashSet<Uri>()
    private val adapter = MediaAdapter()
    private val thumbPool = Executors.newFixedThreadPool(4)
    private var restoringCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
        selectAll = findViewById(R.id.selectAll)
        restore = findViewById(R.id.restore)

        grid.layoutManager = GridLayoutManager(this, 3)
        grid.adapter = adapter
        grid.itemAnimator = null

        selectAll.setOnClickListener { toggleSelectAll() }
        restore.setOnClickListener { restoreSelected() }

        if (hasPermission()) {
            loadTrashed()
        } else {
            requestPermissions(requiredPermissions(), REQUEST_PERMISSION)
        }
    }

    override fun onDestroy() {
        thumbPool.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 权限

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasPermission(): Boolean = requiredPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSION) return
        if (hasPermission()) {
            loadTrashed()
        } else {
            empty.visibility = View.VISIBLE
            empty.setText(R.string.need_permission)
        }
    }

    // ------------------------------------------------------------ 数据

    private fun loadTrashed() {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME
        )
        val loaded = ArrayList<Item>()
        listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to false,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to true
        ).forEach { (collection, isVideo) ->
            runCatching {
                contentResolver.query(collection, projection, args, null)?.use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameColumn =
                        cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        val uri = android.content.ContentUris.withAppendedId(
                            collection,
                            cursor.getLong(idColumn)
                        )
                        loaded += Item(
                            uri = uri,
                            name = cursor.getString(nameColumn) ?: uri.toString(),
                            isVideo = isVideo
                        )
                    }
                }
            }
        }
        items.clear()
        items += loaded.sortedBy { it.name }
        selected.clear()
        adapter.notifyDataSetChanged()
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        updateButtons()
    }

    private fun toggleSelectAll() {
        if (selected.size == items.size) {
            selected.clear()
        } else {
            items.forEach { selected += it.uri }
        }
        adapter.notifyDataSetChanged()
        updateButtons()
    }

    @Suppress("DEPRECATION")
    private fun restoreSelected() {
        if (selected.isEmpty()) return
        val uris = ArrayList(selected)
        val pending = try {
            MediaStore.createTrashRequest(contentResolver, uris, false)
        } catch (t: Throwable) {
            Toast.makeText(this, R.string.restore_failed, Toast.LENGTH_SHORT).show()
            return
        }
        restoringCount = uris.size
        startIntentSenderForResult(pending.intentSender, REQUEST_RESTORE, null, 0, 0, 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_RESTORE) return
        if (resultCode == RESULT_OK) {
            Toast.makeText(
                this,
                getString(R.string.restored, restoringCount),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(this, R.string.restore_failed, Toast.LENGTH_SHORT).show()
        }
        loadTrashed()
    }

    private fun updateButtons() {
        restore.isEnabled = selected.isNotEmpty()
        restore.text = getString(R.string.restore_n, selected.size)
        selectAll.text = getString(
            if (selected.size == items.size && items.isNotEmpty()) R.string.clear_all
            else R.string.select_all
        )
    }

    // ------------------------------------------------------------ 列表

    private inner class MediaAdapter : RecyclerView.Adapter<MediaAdapter.Holder>() {

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.thumb)
            val check: CheckBox = view.findViewById(R.id.check)
            val videoBadge: ImageView = view.findViewById(R.id.videoBadge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_media, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.videoBadge.visibility = if (item.isVideo) View.VISIBLE else View.GONE
            holder.check.isChecked = selected.contains(item.uri)
            holder.thumb.tag = item.uri
            holder.thumb.setImageDrawable(null)
            loadThumbnail(holder.thumb, item)
            holder.itemView.setOnClickListener {
                if (!selected.remove(item.uri)) selected += item.uri
                notifyItemChanged(position)
                updateButtons()
            }
        }

        private fun loadThumbnail(image: ImageView, item: Item) {
            thumbPool.execute {
                val bitmap = runCatching {
                    contentResolver.loadThumbnail(item.uri, Size(300, 300), null)
                }.getOrNull()
                image.post {
                    if (image.tag != item.uri) return@post
                    if (bitmap != null) {
                        image.setImageBitmap(bitmap)
                    } else {
                        image.setImageResource(
                            if (item.isVideo) android.R.drawable.ic_media_play
                            else android.R.drawable.ic_menu_gallery
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val REQUEST_PERMISSION = 1
        const val REQUEST_RESTORE = 2
    }
}
