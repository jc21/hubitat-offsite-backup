/*
 * Offsite Backup - Hubitat app
 * Periodically creates a full hub backup and pushes it offsite via:
 *   - Git repo (GitHub contents API; also GitHub Enterprise via API base URL)
 *   - HTTP POST (raw .lzf bytes as application/octet-stream, filename in X-Filename header)
 * SFTP is not possible from the Hubitat sandbox (no SSH/raw sockets for apps); point the
 * HTTP POST option at a small receiver that writes/sftp's the file instead.
 *
 * Install: Hubitat Package Manager > Install > From a URL >
 *   https://raw.githubusercontent.com/jc21/hubitat-git-backup/master/packageManifest.json
 * or manually: Apps Code > New App > paste > Save, then Apps > Add User App > Offsite Backup.
 */
definition(
    name: "Offsite Backup",
    namespace: "offsitebackup",
    author: "Jamie Curnow",
    description: "Periodic full hub backup pushed to a Git repo and/or an HTTP endpoint.",
    category: "Utility",
    iconUrl: "", iconX2Url: "", iconX3Url: "",
    singleInstance: true,
    importUrl: "https://raw.githubusercontent.com/jc21/hubitat-git-backup/master/offsite-backup.groovy"
)

preferences { page(name: "main") }

def main() {
    dynamicPage(name: "main", title: "Offsite Backup", install: true, uninstall: true) {
        section("Status") {
            paragraph state.status ?: "No backup run yet."
            input "btnNow", "button", title: "Backup now"
        }
        section("Schedule") {
            input "backupTime", "time", title: "Time of day", required: true
            input "everyDays", "number", title: "Run every N days", defaultValue: 1, range: "1..30"
        }
        section("Hub login (only if Hub Login Security is enabled)") {
            input "hubUser", "text", title: "Hub username", required: false
            input "hubPass", "password", title: "Hub password", required: false
        }
        section("Git repo (GitHub API)") {
            input "gitOn", "bool", title: "Enable", defaultValue: false, submitOnChange: true
            if (gitOn) {
                input "gitApi", "text", title: "API base URL", defaultValue: "https://api.github.com"
                input "gitRepo", "text", title: "Repo (owner/name)", required: true
                input "gitBranch", "text", title: "Branch", defaultValue: "main"
                input "gitDir", "text", title: "Folder in repo (optional)", required: false
                input "gitToken", "password", title: "Token (contents: write)", required: true
            }
        }
        section("HTTP POST") {
            input "postOn", "bool", title: "Enable", defaultValue: false, submitOnChange: true
            if (postOn) {
                input "postUrl", "text", title: "URL", required: true
                input "postAuth", "password", title: "Authorization header value (optional, e.g. Bearer xyz)", required: false
            }
        }
        section("Notify on failure") {
            input "notifier", "capability.notification", title: "Notification device", required: false
        }
    }
}

void installed() { initialize() }
void updated() { unschedule(); initialize() }
void initialize() { if (backupTime) schedule(backupTime, runBackup) }

void appButtonHandler(String btn) { if (btn == "btnNow") runBackup(true) }

// Step 1: ask the hub to create a fresh backup, then give it time to finish.
void runBackup(manual = false) {
    if (!manual && state.lastOk && now() - state.lastOk < (everyDays ?: 1) * 86400000L - 3600000L) return
    try {
        httpGet(hubReq("/hub/backup") + [textParser: true]) { }
        setStatus("Backup requested, waiting to download")
        runIn(60, deliver)
    } catch (e) { fail("create backup: ${e.message}") }
}

// Step 2: download the latest backup and push it to every enabled destination.
void deliver() {
    def bytes
    try {
        httpGet(hubReq("/hub/backupDB?fileName=latest") + [contentType: "application/octet-stream"]) { bytes = it.data.getBytes() }
    } catch (e) { fail("download backup: ${e.message}"); return }

    String name = "${location.hub.name.replaceAll(/\W+/, '_')}_${new Date().format('yyyy-MM-dd_HHmm', location.timeZone)}.lzf"
    List errs = []
    if (gitOn)  try { pushGit(bytes, name) }  catch (e) { errs << "git: ${e.message}" }
    if (postOn) try { pushPost(bytes, name) } catch (e) { errs << "post: ${e.message}" }
    if (!gitOn && !postOn) errs << "no destination enabled"

    if (errs) { fail(errs.join("; ")); return }
    state.lastOk = now()
    setStatus("OK: pushed ${name} (${(bytes.length / 1024) as int} KB)")
}

private void pushGit(bytes, String name) {
    String dir = gitDir ? gitDir.replaceAll('^/+|/+$', '') + "/" : ""
    httpPut([
        uri: "${gitApi ?: 'https://api.github.com'}/repos/${gitRepo}/contents/${dir}${name}",
        headers: [Authorization: "Bearer ${gitToken}", Accept: "application/vnd.github+json"],
        requestContentType: "application/json",
        body: [message: "Hub backup ${name}", content: bytes.encodeBase64().toString(), branch: gitBranch ?: "main"],
        timeout: 180
    ]) { }
}

private void pushPost(bytes, String name) {
    Map headers = ["X-Filename": name]
    if (postAuth) headers.Authorization = postAuth
    httpPost([uri: postUrl, headers: headers, requestContentType: "application/octet-stream", body: bytes, timeout: 180]) { }
}

// Request params for the hub's own web API, logging in first if login security is on.
private Map hubReq(String path) {
    Map p = [uri: "http://127.0.0.1:8080${path}", timeout: 180, headers: [:]]
    if (hubUser) {
        httpPost([uri: "http://127.0.0.1:8080/login", body: [username: hubUser, password: hubPass], textParser: true]) { r ->
            p.headers.Cookie = r.headers.find { it.name == "Set-Cookie" }?.value?.split(";")[0]
        }
    }
    p
}

private void setStatus(String s) {
    state.status = "${new Date().format('yyyy-MM-dd HH:mm', location.timeZone)} - ${s}"
    log.info s
}

private void fail(String s) {
    setStatus("FAILED: ${s}")
    log.error s
    notifier?.deviceNotification("Hub backup failed: ${s}")
}
