// Use an integer for version numbers — bump it on every release.
// v7 adds the stream-page capture fallback (MylPlay).
// v8: MylPlay probes the page (title, video element, visible
// text) into the diag lines, allows third-party cookies for
// page checks, presses play from inside the page, captures
// DASH manifests too, and reports page load errors.
version = 8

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
