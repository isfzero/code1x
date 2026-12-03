package com.lumen.core.config

/**
 * The GitHub repository this build was made from (`owner/name`). The Tor, Psiphon and update
 * links are built from it, so the app always reads the branches and releases that its own
 * workflows publish, whichever repository the build ran in.
 */
object SourceRepo {
    const val REPO = BuildConfig.SOURCE_REPO

    /** Base of raw file URLs in this repository, ending with a slash. */
    val RAW_BASE: String = "https://raw.githubusercontent.com/$REPO/"

    /** Base of the GitHub REST API for this repository, ending with a slash. */
    val API_BASE: String = "https://api.github.com/repos/$REPO/"
}
