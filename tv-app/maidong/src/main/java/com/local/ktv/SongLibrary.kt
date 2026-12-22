package com.local.ktv

import org.json.JSONArray
import java.io.File
import java.util.Locale

class SongLibrary {
    @JvmField val rootDir = AppPaths.songsDir
    @JvmField val importDir = AppPaths.importDir
    private val indexFile = AppPaths.catalogFile
    @Volatile private var localSongs: List<Song> = emptyList()
    @Volatile private var remoteSongs: List<Song> = emptyList()
    @JvmField val muse = MuseDatabase()

    fun ensureDirs() {
        rootDir.mkdirs()
        importDir.mkdirs()
        indexFile.parentFile?.mkdirs()
    }

    fun catalogFile(): File = indexFile

    fun scanLocal(): List<Song> {
        ensureDirs()
        val scanned = mutableListOf<Song>()
        scanDir(rootDir, scanned)
        scanDir(importDir, scanned)
        usbRoots().forEach { root ->
                listOf(File(root, "KTV"), File(root, "songs"))
                    .filter(File::exists)
                    .forEach { scanDir(it, scanned) }
            }
        scanned.sortBy { it.title.orEmpty().lowercase(Locale.ROOT) }
        localSongs = scanned
        return scanned.toList()
    }

    fun loadCachedRemote(): List<Song> {
        val cached = mutableListOf<Song>()
        runCatching {
            if (indexFile.exists()) {
                val array = JSONArray(indexFile.readText())
                repeat(array.length()) { cached += Song.remote(array.getJSONObject(it)) }
            }
        }
        remoteSongs = cached
        return cached.toList()
    }

    fun saveRemote(array: JSONArray) {
        ensureDirs()
        indexFile.writeText(array.toString(2))
        loadCachedRemote()
    }

    fun clearRemoteCache(): Boolean {
        remoteSongs = emptyList()
        return indexFile.exists() && indexFile.delete()
    }

    fun allSongs(): List<Song> = localSongs + remoteSongs

    fun categories(): List<String> = linkedSetOf("全部").apply {
        allSongs().forEach { add(it.category?.takeIf(String::isNotEmpty) ?: "其他") }
    }.toList()

    fun languages(): List<String> = linkedSetOf("全部").apply {
        allSongs().forEach { add(it.language?.takeIf(String::isNotEmpty) ?: "其他") }
    }.toList()

    fun singers(): List<String> = linkedSetOf<String>().apply {
        allSongs().forEach { add(it.singer?.takeIf(String::isNotEmpty) ?: "未知歌手") }
    }.toList()

    private fun scanDir(dir: File, scanned: MutableList<Song>) {
        dir.listFiles().orEmpty().forEach { file ->
            when {
                file.isDirectory -> scanDir(file, scanned)
                isSong(file) -> scanned += Song.local(file.absolutePath, file.name)
            }
        }
    }

    companion object {
        private val SIDECAR = Regex(""".*\.(original|accompany)\.(mp3|aac|m4a)""")

        /** U 盘等可插拔存储的根目录。 */
        fun usbRoots(): List<File> = File("/storage").listFiles().orEmpty()
            .filter { it.name != "emulated" && it.name != "self" && it.isDirectory && it.canRead() }

        /** 隐藏文件（macOS 在 U 盘上留的 ._ 文件）和原唱、伴奏附属音轨不算一首歌。 */
        internal fun isSong(file: File): Boolean {
            val name = file.name.lowercase(Locale.ROOT)
            return !name.startsWith(".") &&
                listOf(".mp4", ".mkv", ".avi", ".mp3", ".flac", ".wav").any(name::endsWith) &&
                !SIDECAR.matches(name) &&
                SongFileValidator.meetsSizeRule(file)
        }
    }
}
