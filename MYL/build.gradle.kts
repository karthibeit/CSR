// Use an integer for version numbers — bump it on every release.
// v7 adds the stream-page capture fallback (MylPlay).
version = 7

cloudstream {
    description = "MyList — your own pasted links (HubCloud, HubDrive, Pixeldrain, direct files, stream pages), served from your Raspberry Pi on the home network"
    authors = listOf("Karthi")

    /**
     * Status: 0 = Down, 1 = Ok, 2 = Slow, 3 = Beta
     */
    status = 3

    tvTypes = listOf("Movie")

    language = "en"
}
