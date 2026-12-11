package org.yuzu.yuzu_emu.model

import androidx.annotation.Keep

/** Data representations required when the pinned core resolves its JNI method table. */
@Keep class GameDir(val uriString: String, val deepScan: Boolean)
@Keep class Game(val title: String, val path: String, val programId: String,
                 val developer: String, val version: String, val isHomebrew: Boolean)
@Keep class Patch(val enabled: Boolean, val name: String, val version: String, val type: Int,
                  val programId: String, val titleId: String, val size: Long, val index: Int)
