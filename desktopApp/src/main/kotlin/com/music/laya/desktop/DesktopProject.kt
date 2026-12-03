package com.music.laya.desktop

/**
 * Where this build comes from. Laya is by impin2rex (github.com/impin2rex/Laya, GPL-3.0); this
 * build is published from a fork of it, which is where updates are looked for. The original stays
 * credited in Settings.
 */
internal object DesktopProject {
    /** owner/name of the repository this build's releases are published from. */
    const val REPOSITORY = "towwz/Laya"
    const val URL = "https://github.com/$REPOSITORY"
    /** The most recent releases of every platform; the update checker keeps its own platform's. */
    const val RELEASES_API = "https://api.github.com/repos/$REPOSITORY/releases?per_page=30"

    const val ORIGINAL_URL = "https://github.com/impin2rex/Laya"
}
