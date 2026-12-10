package com.ares.proxmoxmobilemanager

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate

data class ProxmoxConnection(
    val localUrl: String,
    val remoteUrl: String,
    val username: String,
    val password: String,
    val tokenId: String,
    val tokenSecret: String
)

data class ProxmoxNode(
    val node: String,
    val status: String,
    val cpu: Double,
    val maxCpu: Int,
    val mem: Long,
    val maxMem: Long,
    val uptime: Long
)


data class ProxmoxStorage(
    val node: String,
    val storage: String,
    val type: String,
    val content: String,
    val active: Boolean,
    val enabled: Boolean,
    val total: Long,
    val used: Long,
    val avail: Long
)

data class ProxmoxVmConfig(
    val entries: List<Pair<String, String>>
)

data class ProxmoxClusterStatus(
    val clustered: Boolean,
    val name: String,
    val version: String,
    val quorate: Boolean,
    val nodes: List<Pair<String, String>>
 )



data class ProxmoxTask(
    val upid: String,
    val type: String,
    val status: String,
    val exitStatus: String,
    val user: String,
    val startTime: Long,
    val endTime: Long
)

data class ProxmoxReplicationJob(
    val id: String,
    val type: String,
    val target: String,
    val schedule: String,
    val state: String,
    val lastSync: Long,
    val duration: Long,
    val failCount: Int,
    val error: String
)
data class ProxmoxFirewallRule(
    val pos: Int,
    val action: String,
    val type: String,
    val iface: String,
    val source: String,
    val dest: String,
    val proto: String,
    val dport: String,
    val sport: String,
    val comment: String,
    val enable: Boolean
)
data class ProxmoxVm(
    val node: String,
    val vmid: Int,
    val name: String,
    val type: String,
    val status: String,
    val cpu: Double,
    val mem: Long,
    val maxMem: Long,
    val maxDisk: Long
) {
    val isRunning: Boolean get() = status.equals("running", ignoreCase = true)
    val isQemu: Boolean get() = type.equals("qemu", ignoreCase = true)
}

class ProxmoxApi {
    private val localTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val localSslSocketFactory: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(localTrustManager), java.security.SecureRandom())
        }.socketFactory
    }

    private val localHostnameVerifier = HostnameVerifier { _, _ -> true }

    private fun openConnection(url: URL, base: String, connection: ProxmoxConnection): HttpURLConnection {
        val http = url.openConnection() as HttpURLConnection
        if (base == connection.localUrl.trim().trimEnd('/') && http is HttpsURLConnection) {
            http.sslSocketFactory = localSslSocketFactory
            http.hostnameVerifier = localHostnameVerifier
        }
        return http
    }

    private var localTicket: String? = null
    private var localCsrf: String? = null
    private var localUser: String? = null
    private var remoteTicket: String? = null
    private var remoteCsrf: String? = null
    private var remoteUser: String? = null
    private var remoteBase: String? = null

    private suspend fun ensureLocalLogin(base: String, connection: ProxmoxConnection) {
        if (base != connection.localUrl.trim().trimEnd('/')) return
        if (connection.username.isBlank() || connection.password.isBlank()) throw IllegalStateException("Za lokalno spajanje upiši korisničko ime i lozinku.")
        if (localTicket != null && localUser == connection.username) return
        withContext(Dispatchers.IO) {
            val url = URL(base.trimEnd('/') + "/api2/json/access/ticket")
            val conn = openConnection(url, base, connection).apply {
                connectTimeout = 5000; readTimeout = 7000; requestMethod = "POST"; doOutput = true
                setRequestProperty("Accept", "application/json"); setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                val loginUser = connection.username.trim().let { if (it.contains("@")) it else "$it@pam" }
                val form = "username=" + URLEncoder.encode(loginUser, "UTF-8") + "&password=" + URLEncoder.encode(connection.password, "UTF-8")
                conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IllegalStateException(if (code == 401) "Lokalna prijava nije uspjela: korisničko ime ili lozinka nisu ispravni." else "Proxmox prijava HTTP $code: $body")
                val data = JSONObject(body).getJSONObject("data")
                localTicket = data.getString("ticket")
                localCsrf = data.optString("CSRFPreventionToken").ifBlank { null }
                localUser = data.optString("username", connection.username.trim())
            } finally { conn.disconnect() }
        }
    }

    private suspend fun ensureRemoteConsoleLogin(base: String, connection: ProxmoxConnection) {
        val loginUser = connection.username.trim().let { if (it.contains("@")) it else "$it@pam" }
        if (connection.username.isBlank() || connection.password.isBlank()) return
        if (remoteTicket != null && remoteUser == loginUser && remoteBase == base.trimEnd('/')) return
        withContext(Dispatchers.IO) {
            val url = URL(base.trimEnd('/') + "/api2/json/access/ticket")
            val conn = openConnection(url, base, connection).apply {
                connectTimeout = 7000; readTimeout = 10000; requestMethod = "POST"; doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                val form = "username=" + URLEncoder.encode(loginUser, "UTF-8") + "&password=" + URLEncoder.encode(connection.password, "UTF-8")
                conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IllegalStateException(if (code == 401) "Udaljena prijava nije uspjela: provjeri korisničko ime i lozinku." else "Proxmox udaljena prijava HTTP $code: $body")
                val data = JSONObject(body).getJSONObject("data")
                remoteTicket = data.getString("ticket")
                remoteCsrf = data.optString("CSRFPreventionToken").ifBlank { null }
                remoteUser = loginUser
                remoteBase = base.trimEnd('/')
            } finally { conn.disconnect() }
        }
    }

    suspend fun getConsoleAuthHeaders(base: String, connection: ProxmoxConnection): Map<String, String> {
        ensureLocalLogin(base, connection)
        if (base == connection.localUrl.trim().trimEnd('/') && localTicket != null) {
            return buildMap {
                put("Cookie", "PVEAuthCookie=" + localTicket)
                localCsrf?.let { put("CSRFPreventionToken", it) }
            }
        }
        if (connection.username.isNotBlank() && connection.password.isNotBlank()) {
            ensureRemoteConsoleLogin(base, connection)
            if (remoteTicket != null && remoteBase == base.trimEnd('/')) {
                return buildMap {
                    put("Cookie", "PVEAuthCookie=" + remoteTicket)
                    remoteCsrf?.let { put("CSRFPreventionToken", it) }
                }
            }
        }
        if (connection.tokenId.isBlank() || connection.tokenSecret.isBlank()) throw IllegalStateException("Za udaljenu konzolu upiši korisničko ime i lozinku ili API token ID i Secret.")
        return mapOf("Authorization" to "PVEAPIToken=" + connection.tokenId + "=" + connection.tokenSecret)
    }

    private fun applyAuth(conn: HttpURLConnection, base: String, connection: ProxmoxConnection) {
        if (base == connection.localUrl.trim().trimEnd('/') && localTicket != null) {
            conn.setRequestProperty("Cookie", "PVEAuthCookie=" + localTicket)
            localCsrf?.let { conn.setRequestProperty("CSRFPreventionToken", it) }
        } else {
            if (connection.tokenId.isBlank() || connection.tokenSecret.isBlank()) throw IllegalStateException("Za udaljeni pristup upiši API token ID i Secret.")
            conn.setRequestProperty("Authorization", "PVEAPIToken=" + connection.tokenId + "=" + connection.tokenSecret)
        }
    }

    suspend fun findReachableBase(connection: ProxmoxConnection): String? {
        val candidates = listOf(connection.localUrl, connection.remoteUrl)
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() }
            .distinct()

        for (base in candidates) {
            try {
                request(base, "/api2/json/version", connection, 3500)
                return base
            } catch (_: Exception) {
                // Try the next endpoint.
            }
        }
        return null
    }

    suspend fun getServerIdentity(base: String, connection: ProxmoxConnection): String =
        withContext(Dispatchers.IO) {
            try {
                val json = request(base, "/api2/json/cluster/status", connection, 7000)
                val data = json.optJSONArray("data")
                if (data != null && data.length() > 0) {
                    return@withContext (0 until data.length()).map { i ->
                        val item = data.getJSONObject(i)
                        listOf(item.optString("type"), item.optString("name"), item.optString("id")).joinToString(":")
                    }.sorted().joinToString("|")
                }
            } catch (_: Exception) { }
            val nodes = getNodes(base, connection)
            nodes.map { it.node + ":" + it.maxCpu }.sorted().joinToString("|")
        }

    suspend fun getClusterStatus(base: String, connection: ProxmoxConnection): ProxmoxClusterStatus =
        withContext(Dispatchers.IO) {
            val json = request(base, "/api2/json/cluster/status", connection, 7000)
            val data = json.optJSONArray("data") ?: return@withContext ProxmoxClusterStatus(false, "", "", true, emptyList())
            var clusterName = ""
            var version = ""
            var quorate = true
            val members = mutableListOf<Pair<String, String>>()
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                when (item.optString("type")) {
                    "cluster" -> {
                        clusterName = item.optString("name")
                        version = item.optString("version")
                        quorate = item.optBoolean("quorate", true)
                    }
                    "node" -> members += item.optString("name") to item.optString("online", "0")
                }
            }
            ProxmoxClusterStatus(clusterName.isNotBlank(), clusterName, version, quorate, members)
        }
    suspend fun createCluster(base: String, connection: ProxmoxConnection, name: String, link0: String = "") = withContext(Dispatchers.IO) {
        val form = "clustername=" + URLEncoder.encode(name.trim(), "UTF-8")
        requestWrite(base, "/api2/json/cluster/config", connection, "POST", 15000, form)
    }

    suspend fun joinCluster(base: String, connection: ProxmoxConnection, hostname: String, password: String, fingerprint: String, link0: String = "", force: Boolean = false) = withContext(Dispatchers.IO) {
        val parts = mutableListOf("hostname="+URLEncoder.encode(hostname.trim(),"UTF-8"),"password="+URLEncoder.encode(password,"UTF-8"),"fingerprint="+URLEncoder.encode(fingerprint.trim(),"UTF-8"))
        if(link0.isNotBlank()) parts += "link0="+URLEncoder.encode(link0.trim(),"UTF-8")
        if(force) parts += "force=1"
        requestWrite(base, "/api2/json/cluster/config/join", connection, "POST", 20000, parts.joinToString("&"))
    }

    suspend fun getClusterJoinInfo(base: String, connection: ProxmoxConnection): JSONObject =
        withContext(Dispatchers.IO) {
            request(base, "/api2/json/cluster/config/join", connection, 7000).optJSONObject("data") ?: JSONObject()
        }

    suspend fun getNodeSyslog(base: String, connection: ProxmoxConnection, node: ProxmoxNode): List<String> =
        withContext(Dispatchers.IO) {
            val json = request(base, "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}/syslog?limit=200", connection, 7000)
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item = data.getJSONObject(i)
                    add(item.optString("t", item.optString("msg", item.toString())))
                }
            }
        }

    suspend fun getNodeAptUpdates(base: String, connection: ProxmoxConnection, node: ProxmoxNode): List<Pair<String,String>> =
        withContext(Dispatchers.IO) {
            val json = request(base, "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}/apt/update", connection, 10000)
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item = data.getJSONObject(i)
                    add(item.optString("Package") to item.optString("Version"))
                }
            }
        }

    suspend fun getNodeDisks(base: String, connection: ProxmoxConnection, node: ProxmoxNode): List<String> =
        withContext(Dispatchers.IO) {
            val results = mutableListOf<String>()
            val nodePath = "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}"
            try {
                val data = request(base, "$nodePath/disks/list", connection, 10000).optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val path = item.optString("devpath", item.optString("path", "Nepoznat uređaj"))
                        val model = item.optString("model", "Model nije naveden")
                        val size = item.optLong("size", 0L)
                        val sizeText = if (size > 0L) String.format(java.util.Locale.getDefault(), "%.1f GB", size / 1_000_000_000.0) else "Veličina nije dostupna"
                        val type = item.optString("type", "disk")
                        val usage = if (item.optBoolean("used")) "U upotrebi" else "Slobodan / neoznačen"
                        results.add("FIZIČKI DISK • $path  •  $model  •  $sizeText  •  $type  •  $usage")
                    }
                }
            } catch (_: Exception) {
                results.add("DIAGNOSTIKA • Fizički diskovi nisu dostupni preko Proxmox API-ja; provjeri dozvole korisnika i endpoint.")
            }

            // Proxmox exposes ZFS pools separately from the physical disk inventory.
            // Keep physical disk results available even when this endpoint is unsupported or permission-denied.
            try {
                val data = request(base, "$nodePath/disks/zfs", connection, 10000).optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val name = item.optString("name", item.optString("pool", "ZFS pool"))
                        val health = item.optString("health", item.optString("status", "status nije dostupan"))
                        val size = item.optLong("size", 0L)
                        val allocated = item.optLong("alloc", item.optLong("allocated", 0L))
                        val free = item.optLong("free", 0L)
                        fun zfsSize(value: Long): String = when {
                            value <= 0L -> "—"
                            value >= 1_000_000_000L -> String.format(java.util.Locale.getDefault(), "%.1f GB", value / 1_000_000_000.0)
                            else -> String.format(java.util.Locale.getDefault(), "%.0f MB", value / 1_000_000.0)
                        }
                        val capacity = if (size > 0L) " • kapacitet: ${zfsSize(size)}" else ""
                        val used = if (allocated > 0L) " • zauzeto: ${zfsSize(allocated)}" else ""
                        val available = if (free > 0L) " • slobodno: ${zfsSize(free)}" else ""
                        results.add("ZFS POOL • $name • stanje: $health$capacity$used$available")
                    }
                }
            } catch (_: Exception) {
                results.add("DIAGNOSTIKA • ZFS poolovi nisu dostupni preko Proxmox API-ja; provjeri dozvole korisnika i podršku nodea.")
            }
            results
        }

    suspend fun getNodeNetwork(base: String, connection: ProxmoxConnection, node: ProxmoxNode): List<String> =
        withContext(Dispatchers.IO) {
            val path = "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}/network"
            val data = request(base, path, connection, 10000).optJSONArray("data")
                ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val iface = item.optString("iface", "nepoznato")
                    val type = item.optString("type", "interface")
                    val active = if (item.optBoolean("active", false)) "aktivno" else "neaktivno"
                    val autostart = if (item.optBoolean("autostart", false)) "autostart" else "bez autostarta"
                    val ipv4Address = item.optString("address").trim()
                    val ipv4Mask = item.optString("netmask").trim()
                    val ipv4 = ipv4Address.takeIf { it.isNotBlank() }?.let {
                        it + if (ipv4Mask.isNotBlank() && !it.contains('/')) "/$ipv4Mask" else ""
                    }.orEmpty()
                    val ipv6Address = item.optString("address6").trim()
                    val ipv6Mask = item.optString("netmask6").trim()
                    val ipv6 = ipv6Address.takeIf { it.isNotBlank() }?.let {
                        it + if (ipv6Mask.isNotBlank() && !it.contains('/')) "/$ipv6Mask" else ""
                    }.orEmpty()
                    val addresses = listOfNotNull(
                        ipv4.takeIf { it.isNotBlank() }?.let { "IPv4: $it" },
                        ipv6.takeIf { it.isNotBlank() }?.let { "IPv6: $it" }
                    ).joinToString(" • ")
                    val gateway = item.optString("gateway").takeIf { it.isNotBlank() }?.let { " • gateway: $it" }.orEmpty()
                    val gateway6 = item.optString("gateway6").takeIf { it.isNotBlank() }?.let { " • gateway IPv6: $it" }.orEmpty()
                    val bridge = item.optString("bridge_ports").takeIf { it.isNotBlank() }?.let { " • portovi: $it" }.orEmpty()
                    add("$iface • $type • $active • $autostart" +
                        (if (addresses.isNotBlank()) " • $addresses" else " • IP adresa nije konfigurirana") + gateway + gateway6 + bridge)
                }
            }.sorted()
        }

    suspend fun getNodeFirewallRules(base: String, connection: ProxmoxConnection, node: ProxmoxNode): List<ProxmoxFirewallRule> =
        withContext(Dispatchers.IO) {
            val path = "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}/firewall/rules"
            val data = request(base, path, connection, 10000).optJSONArray("data")
                ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    add(
                        ProxmoxFirewallRule(
                            pos = item.optInt("pos"),
                            action = item.optString("action"),
                            type = item.optString("type"),
                            iface = item.optString("iface"),
                            source = item.optString("source"),
                            dest = item.optString("dest"),
                            proto = item.optString("proto"),
                            dport = item.optString("dport"),
                            sport = item.optString("sport"),
                            comment = item.optString("comment"),
                            enable = item.optBoolean("enable", true)
                        )
                    )
                }
            }
        }

    suspend fun controlNode(base: String, connection: ProxmoxConnection, node: ProxmoxNode, action: String) {
        require(action == "reboot" || action == "shutdown") { "Nepoznata radnja za node." }
        post(base, "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}/status", connection, 10000, "command=" + URLEncoder.encode(action, "UTF-8"))
    }
    suspend fun getNodes(base: String, connection: ProxmoxConnection): List<ProxmoxNode> =
        withContext(Dispatchers.IO) {
            val json = request(base, "/api2/json/nodes", connection, 7000)
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item = data.getJSONObject(i)
                    add(
                        ProxmoxNode(
                            node = item.optString("node"),
                            status = item.optString("status"),
                            cpu = item.optDouble("cpu"),
                            maxCpu = item.optInt("maxcpu"),
                            mem = item.optLong("mem"),
                            maxMem = item.optLong("maxmem"),
                            uptime = item.optLong("uptime")
                        )
                    )
                }
            }
        }


    suspend fun getVms(base: String, connection: ProxmoxConnection): List<ProxmoxVm> =
        withContext(Dispatchers.IO) {
            val json = request(base, "/api2/json/cluster/resources?type=vm", connection, 7000)
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item = data.getJSONObject(i)
                    val type = item.optString("type")
                    val vmid = item.optInt("vmid", -1)
                    if (vmid > 0 && (type == "qemu" || type == "lxc")) {
                        add(
                            ProxmoxVm(
                                node = item.optString("node"),
                                vmid = vmid,
                                name = item.optString("name", "$type-$vmid"),
                                type = type,
                                status = item.optString("status", "unknown"),
                                cpu = item.optDouble("cpu", 0.0),
                                mem = item.optLong("mem", 0),
                                maxMem = item.optLong("maxmem", 0),
                                maxDisk = item.optLong("maxdisk", 0)
                            )
                        )
                    }
                }
            }.sortedWith(compareBy({ it.node }, { it.vmid }))
        }

    suspend fun getVmConfig(base: String, connection: ProxmoxConnection, vm: ProxmoxVm): ProxmoxVmConfig =
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val json = request(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/${endpoint}/${vm.vmid}/config", connection, 7000)
            val data = json.optJSONObject("data") ?: return@withContext ProxmoxVmConfig(emptyList())
            val keys = data.keys().asSequence().toList().sorted()
            ProxmoxVmConfig(keys.map { key ->
                val value = data.opt(key)
                key to if (value == null || value == org.json.JSONObject.NULL) "" else value.toString()
            })
        }

    /**
     * Reads guest IP addresses. QEMU uses the QEMU guest agent; LXC uses the Proxmox interfaces endpoint.
     */
    /**
     * Runs an in-guest command through Proxmox's QEMU guest agent or LXC exec API.
     * QEMU requires the guest agent to be installed and enabled in the VM.
     */
    suspend fun executeGuestCommand(
        base: String,
        connection: ProxmoxConnection,
        vm: ProxmoxVm,
        command: String
    ): String = withContext(Dispatchers.IO) {
        require(vm.isRunning) { "Guest mora biti pokrenut." }
        require(command.isNotBlank()) { "Naredba ne smije biti prazna." }
        require(command.length <= 4000) { "Naredba je predugačka (maksimalno 4000 znakova)." }

        val node = URLEncoder.encode(vm.node, "UTF-8")
        val endpoint = if (vm.isQemu) "qemu" else "lxc"
        val encodedCommand = URLEncoder.encode(command, "UTF-8")
        val path = if (vm.isQemu) {
            "/api2/json/nodes/$node/qemu/${vm.vmid}/agent/exec"
        } else {
            "/api2/json/nodes/$node/lxc/${vm.vmid}/exec"
        }
        val response = requestWrite(
            base, path, connection, "POST", 15000,
            "command=" + URLEncoder.encode("/bin/sh", "UTF-8") +
                "&command=" + URLEncoder.encode("-lc", "UTF-8") +
                "&command=$encodedCommand"
        )
        val data = response.optJSONObject("data")
        val pid = data?.optInt("pid", -1) ?: -1
        if (vm.isQemu) {
            require(pid > 0) { "Proxmox nije vratio PID. Provjeri je li QEMU Guest Agent instaliran i uključen u VM konfiguraciji." }
            // QEMU agent exec returns asynchronously; poll for completion and output.
            var last = ""
            repeat(15) {
                delay(1000)
                val poll = request(
                    base,
                    "/api2/json/nodes/$node/qemu/${vm.vmid}/agent/exec-status?pid=$pid",
                    connection, 8000
                )
                val result = poll.optJSONObject("data") ?: JSONObject()
                last = result.optString("out-data") + result.optString("err-data")
                if (result.optBoolean("exited")) {
                    val code = result.optInt("exitcode", 0)
                    return@withContext "Exit code: $code\n" + last.ifBlank { "(nema izlaznog teksta)" }
                }
            }
            "Naredba je pokrenuta, ali rezultat još nije stigao. PID: $pid\n$last"
        } else {
            val upid = response.optJSONObject("data")?.optString("upid").orEmpty()
            if (upid.isBlank()) response.toString() else {
                val task = runTaskAndWait(base, connection, vm.node, response)
                "LXC exec zadatak završen.\n$task"
            }
        }
    }

    suspend fun getGuestIpAddresses(base: String, connection: ProxmoxConnection, vm: ProxmoxVm): List<String> =
        withContext(Dispatchers.IO) {
            if (!vm.isRunning) return@withContext emptyList()
            val path = if (vm.isQemu) {
                "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/qemu/${vm.vmid}/agent/network-get-interfaces"
            } else {
                "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/lxc/${vm.vmid}/interfaces"
            }
            val response = request(base, path, connection, 10000)
            val data = response.optJSONObject("data")
            val interfaces = data?.optJSONArray("result")
                ?: data?.optJSONArray("interfaces")
                ?: response.optJSONArray("data")
                ?: return@withContext emptyList()
            val results = linkedSetOf<String>()
            for (i in 0 until interfaces.length()) {
                val iface = interfaces.optJSONObject(i) ?: continue
                val name = iface.optString("name").ifBlank { iface.optString("iface") }
                    .ifBlank { iface.optString("ifname") }.ifBlank { "Sučelje ${i + 1}" }
                val addresses = linkedSetOf<String>()

                // QEMU Guest Agent format: ip-addresses[].ip-address.
                val qemuIps = iface.optJSONArray("ip-addresses")
                if (qemuIps != null) {
                    for (j in 0 until qemuIps.length()) {
                        val ip = qemuIps.optJSONObject(j) ?: continue
                        val address = ip.optString("ip-address").trim()
                        val type = ip.optString("ip-address-type")
                        if (isUsableGuestIp(address) &&
                            (type.isBlank() || type.equals("ipv4", true) || type.equals("ipv6", true))) {
                            addresses.add(address)
                        }
                    }
                }

                // LXC interfaces format: inet[] / inet6[] with address and prefix.
                for (key in listOf("inet", "inet6")) {
                    val list = iface.optJSONArray(key) ?: continue
                    for (j in 0 until list.length()) {
                        val item = list.optJSONObject(j) ?: continue
                        val address = item.optString("address").trim()
                        if (isUsableGuestIp(address)) {
                            val prefix = item.optString("prefix").ifBlank { item.optString("prefixlen") }
                                .ifBlank { item.optString("netmask") }.takeIf { it.isNotBlank() }
                            addresses.add(if (prefix == null || address.contains('/')) address else "$address/$prefix")
                        }
                    }
                }
                addresses.forEach { results.add("$name • $it") }
            }
            results.toList().sorted()
        }

    private fun isUsableGuestIp(address: String): Boolean {
        val ip = address.substringBefore('/').trim().lowercase()
        if (ip.isBlank() || ip == "127.0.0.1" || ip == "::1") return false
        return ip.contains('.') || ip.contains(':')
    }

    suspend fun startVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm) {
        postAction(base, connection, vm, "start")
    }

    suspend fun stopVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm) {
        postAction(base, connection, vm, "stop")
    }

    suspend fun rebootVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm) { postAction(base, connection, vm, "reboot") }
    suspend fun shutdownVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm) { postAction(base, connection, vm, "shutdown") }
    suspend fun resetVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm) {
        if (!vm.isQemu) throw IllegalStateException("Reset je dostupan za QEMU VM.")
        postAction(base, connection, vm, "reset")
    }

    /**
     * Creates a real guest through the Proxmox API and waits for the task to finish.
     * QEMU guests are created with an empty boot disk; attach an ISO before first boot.
     * LXC guests require an existing template such as local:vztmpl/debian-12-standard_*.tar.zst.
     */
    suspend fun createGuest(
        base: String,
        connection: ProxmoxConnection,
        node: String,
        kind: String,
        vmid: Int,
        name: String,
        cores: Int,
        memoryMb: Int,
        diskGb: Int,
        storage: String,
        bridge: String,
        template: String = "",
        rootPassword: String = ""
    ) {
        withContext(Dispatchers.IO) {
            require(vmid in 100..999999999) { "VMID mora biti između 100 i 999999999." }
            require(name.isNotBlank()) { "Upiši naziv VM-a ili LXC-a." }
            require(cores in 1..256) { "Broj jezgri mora biti između 1 i 256." }
            require(memoryMb in 128..1048576) { "RAM mora biti između 128 i 1048576 MB." }
            require(diskGb in 1..65536) { "Disk mora biti između 1 i 65536 GB." }
            require(storage.isNotBlank()) { "Odaberi storage za disk." }
            require(bridge.isNotBlank()) { "Upiši mrežni bridge, npr. vmbr0." }
            val isLxc = kind.equals("lxc", ignoreCase = true)
            if (isLxc) {
                require(template.isNotBlank()) { "Za LXC upiši postojeći template, npr. local:vztmpl/debian-12-standard_*.tar.zst." }
                require(rootPassword.length >= 8) { "Lozinka za root u LXC-u mora imati najmanje 8 znakova." }
            }
            val fields = linkedMapOf<String, String>()
            fields["vmid"] = vmid.toString()
            fields[if (isLxc) "hostname" else "name"] = name.trim()
            fields["cores"] = cores.toString()
            fields["memory"] = memoryMb.toString()
            if (isLxc) {
                fields["swap"] = "512"
                fields["rootfs"] = "$storage:$diskGb"
                fields["net0"] = "name=eth0,bridge=$bridge,ip=dhcp"
                fields["ostemplate"] = template.trim()
                fields["password"] = rootPassword
                fields["unprivileged"] = "1"
                fields["ostype"] = "debian"
            } else {
                fields["scsihw"] = "virtio-scsi-pci"
                fields["scsi0"] = "$storage:$diskGb"
                fields["net0"] = "virtio,bridge=$bridge"
                fields["ostype"] = "l26"
            }
            val form = fields.entries.joinToString("&") { (key, value) ->
                URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
            }
            val endpoint = if (isLxc) "lxc" else "qemu"
            val response = post(
                base,
                "/api2/json/nodes/${URLEncoder.encode(node, "UTF-8")}/$endpoint",
                connection,
                15000,
                form
            )
            runTaskAndWait(base, connection, node, response)
        }
    }

    suspend fun getStorage(base: String, connection: ProxmoxConnection): List<ProxmoxStorage> =
        withContext(Dispatchers.IO) {
            val nodeList = getNodes(base, connection)
            val byNodeAndStorage = linkedMapOf<Pair<String, String>, ProxmoxStorage>()

            // Runtime endpoint supplies active/usage information for each node.
            for (node in nodeList) {
                try {
                    val json = request(base, "/api2/json/nodes/${URLEncoder.encode(node.node, "UTF-8")}/storage", connection, 7000)
                    val data = json.optJSONArray("data") ?: continue
                    for (i in 0 until data.length()) {
                        val item = data.getJSONObject(i)
                        val id = item.optString("storage")
                        if (id.isBlank()) continue
                        byNodeAndStorage[node.node to id] = ProxmoxStorage(
                            node.node, id, item.optString("type"), item.optString("content"),
                            item.optBoolean("active"), item.optBoolean("enabled"),
                            item.optLong("total"), item.optLong("used"), item.optLong("avail")
                        )
                    }
                } catch (_: Exception) { }
            }

            // The cluster-wide config endpoint is a fallback for storage types (including ZFS)
            // that may be omitted from a node's runtime response.
            try {
                val json = request(base, "/api2/json/storage", connection, 7000)
                val data = json.optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val item = data.getJSONObject(i)
                        val id = item.optString("storage")
                        if (id.isBlank()) continue
                        val type = item.optString("type")
                        val content = item.optString("content")
                        val allowedNodes = item.optString("nodes")
                            .split(',').map { it.trim() }.filter { it.isNotBlank() }
                        val targetNodes = if (allowedNodes.isEmpty()) nodeList.map { it.node } else allowedNodes
                        for (nodeName in targetNodes) {
                            val key = nodeName to id
                            val existing = byNodeAndStorage[key]
                            if (existing != null) {
                                byNodeAndStorage[key] = existing.copy(
                                    type = type.ifBlank { existing.type },
                                    content = content.ifBlank { existing.content },
                                    enabled = item.optBoolean("disable", false).not() && existing.enabled
                                )
                            } else {
                                byNodeAndStorage[key] = ProxmoxStorage(
                                    nodeName, id, type, content,
                                    active = false,
                                    enabled = !item.optBoolean("disable", false),
                                    total = 0L, used = 0L, avail = 0L
                                )
                            }
                        }
                    }
                }
            } catch (_: Exception) { }

            byNodeAndStorage.values.toList()
        }

    suspend fun getLxcTemplates(base: String, connection: ProxmoxConnection, node: String, storage: String): List<String> =
        withContext(Dispatchers.IO) {
            val path = "/api2/json/nodes/${URLEncoder.encode(node, "UTF-8")}/storage/${URLEncoder.encode(storage, "UTF-8")}/content?content=vztmpl"
            val data = request(base, path, connection, 8000).optJSONArray("data") ?: return@withContext emptyList()
            (0 until data.length()).mapNotNull { index ->
                data.optJSONObject(index)?.optString("volid")?.takeIf { !it.isNullOrBlank() }
            }.distinct().sorted()
        }

    suspend fun createSnapshot(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, snapName: String, description: String = "") {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val params = "snapname=" + URLEncoder.encode(snapName, "UTF-8") +
                if (description.isBlank()) "" else "&description=" + URLEncoder.encode(description, "UTF-8")
            runTaskAndWait(base, connection, vm.node, post(base, "/api2/json/nodes/${vm.node}/$endpoint/${vm.vmid}/snapshot", connection, 10000, params))
        }
    }


    suspend fun updateVmConfig(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, key: String, value: String) {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val form = URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
            requestWrite(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/config", connection, "PUT", 10000, form)
        }
    }

    suspend fun getSnapshots(base: String, connection: ProxmoxConnection, vm: ProxmoxVm): List<Pair<String,String>> =
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val json = request(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/snapshot", connection, 7000)
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until data.length()) {
                    val item=data.getJSONObject(i)
                    add(item.optString("name") to item.optString("description"))
                }
            }
        }

    suspend fun deleteSnapshot(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, name: String) {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val path="/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/snapshot/${URLEncoder.encode(name, "UTF-8")}"
            runTaskAndWait(base, connection, vm.node, requestWrite(base,path,connection,"DELETE",10000))
        }
    }

    suspend fun rollbackSnapshot(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, name: String) {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val path="/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/snapshot/${URLEncoder.encode(name, "UTF-8")}/rollback"
            runTaskAndWait(base, connection, vm.node, requestWrite(base,path,connection,"POST",10000))
        }
    }

    suspend fun cloneVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, newId: Int, newName: String, full: Boolean) {
        withContext(Dispatchers.IO) {
            if (!vm.isQemu) throw IllegalStateException("Clone je trenutno omogućen za QEMU VM.")
            val form="newid=$newId&name="+URLEncoder.encode(newName,"UTF-8")+"&full="+if(full)"1" else "0"
            runTaskAndWait(base, connection, vm.node, post(base,"/api2/json/nodes/${vm.node}/qemu/${vm.vmid}/clone",connection,10000,form))
        }
    }

    suspend fun migrateVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, target: String, online: Boolean) {
        withContext(Dispatchers.IO) {
            val endpoint=if(vm.isQemu)"qemu" else "lxc"
            val form="target="+URLEncoder.encode(target,"UTF-8")+"&online="+if(online)"1" else "0"
            runTaskAndWait(base,connection,target,post(base,"/api2/json/nodes/${vm.node}/$endpoint/${vm.vmid}/status/migrate",connection,10000,form))
        }
    }

    suspend fun getNodeTasks(base: String, connection: ProxmoxConnection, node: String, limit: Int = 100): List<ProxmoxTask> = withContext(Dispatchers.IO) {
        val encodedNode = URLEncoder.encode(node, "UTF-8")
        val json = request(base, "/api2/json/nodes/$encodedNode/tasks?limit=$limit", connection, 7000)
        val data = json.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until data.length()) {
                val x = data.getJSONObject(i)
                add(ProxmoxTask(x.optString("upid"), x.optString("type"), x.optString("status"), x.optString("exitstatus"), x.optString("user"), x.optLong("starttime"), x.optLong("endtime")))
            }
        }
    }

    suspend fun getTaskLog(base: String, connection: ProxmoxConnection, node: String, upid: String, limit: Int = 500): List<String> = withContext(Dispatchers.IO) {
        val encodedNode = URLEncoder.encode(node, "UTF-8")
        val encodedUpid = URLEncoder.encode(upid, "UTF-8")
        val json = request(base, "/api2/json/nodes/$encodedNode/tasks/$encodedUpid/log?limit=$limit", connection, 10000)
        val data = json.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until data.length()) {
                val row = data.optJSONObject(i) ?: continue
                val text = row.optString("t")
                if (text.isNotBlank()) add(text)
            }
        }
    }

    suspend fun getTasks(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, limit: Int = 100): List<ProxmoxTask> = withContext(Dispatchers.IO) {
        val endpoint = if (vm.isQemu) "qemu" else "lxc"
        val json = request(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/tasks?limit=$limit", connection, 7000)
        val data = json.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until data.length()) {
                val x = data.getJSONObject(i)
                add(ProxmoxTask(x.optString("upid"), x.optString("type"), x.optString("status"), x.optString("exitstatus"), x.optString("user"), x.optLong("starttime"), x.optLong("endtime")))
            }
        }
    }

    suspend fun getReplicationJobs(base: String, connection: ProxmoxConnection): List<ProxmoxReplicationJob> = withContext(Dispatchers.IO) {
        val json = request(base, "/api2/json/cluster/replication", connection, 7000)
        val data = json.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until data.length()) {
                val x = data.getJSONObject(i)
                add(ProxmoxReplicationJob(
                    id = x.optString("id"),
                    type = x.optString("type"),
                    target = x.optString("target"),
                    schedule = x.optString("schedule"),
                    state = x.optString("state", x.optString("status")),
                    lastSync = x.optLong("last_sync"),
                    duration = x.optLong("duration"),
                    failCount = x.optInt("fail_count"),
                    error = x.optString("error")
                ))
            }
        }
    }

    suspend fun getFirewallRules(base: String, connection: ProxmoxConnection, vm: ProxmoxVm): List<ProxmoxFirewallRule> = withContext(Dispatchers.IO) {
        val endpoint = if (vm.isQemu) "qemu" else "lxc"
        val json = request(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/firewall/rules", connection, 7000)
        val data = json.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until data.length()) {
                val x = data.getJSONObject(i)
                add(ProxmoxFirewallRule(x.optInt("pos"),x.optString("action"),x.optString("type"),x.optString("iface"),x.optString("source"),x.optString("dest"),x.optString("proto"),x.optString("dport"),x.optString("sport"),x.optString("comment"),x.optBoolean("enable", true)))
            }
        }
    }

    suspend fun addFirewallRule(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, action: String, type: String = "in", enable: Boolean = true, comment: String = "", iface: String = "", source: String = "", dest: String = "", proto: String = "", dport: String = "", sport: String = "") {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val parts = mutableListOf("action=" + URLEncoder.encode(action, "UTF-8"), "type=" + URLEncoder.encode(type, "UTF-8"), "enable=" + if (enable) "1" else "0")
            listOf("comment" to comment, "iface" to iface, "source" to source, "dest" to dest, "proto" to proto, "dport" to dport, "sport" to sport).forEach { (key, value) ->
                if (value.isNotBlank()) parts += key + "=" + URLEncoder.encode(value, "UTF-8")
            }
            val path = "/api2/json/nodes/" + URLEncoder.encode(vm.node, "UTF-8") + "/" + endpoint + "/" + vm.vmid + "/firewall/rules"
            requestWrite(base, path, connection, "POST", 10000, parts.joinToString("&"))
        }
    }

    suspend fun setFirewallRuleEnabled(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, pos: Int, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            requestWrite(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/firewall/rules/$pos", connection, "PUT", 10000, "enable=" + if (enabled) "1" else "0")
        }
    }

    suspend fun deleteFirewallRule(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, pos: Int) {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            requestWrite(base, "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}/firewall/rules/$pos", connection, "DELETE", 10000)
        }
    }

    suspend fun deleteGuest(base: String, connection: ProxmoxConnection, vm: ProxmoxVm) {
        withContext(Dispatchers.IO) {
            require(!vm.isRunning) { "Prije brisanja zaustavi VM/LXC." }
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val path = "/api2/json/nodes/${URLEncoder.encode(vm.node, "UTF-8")}/$endpoint/${vm.vmid}"
            runTaskAndWait(base, connection, vm.node, requestWrite(base, path, connection, "DELETE", 15000))
        }
    }

    suspend fun backupVm(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, storage: String? = null) {
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            val params = storage?.trim()?.takeIf { it.isNotBlank() }?.let {
                "storage=" + URLEncoder.encode(it, "UTF-8")
            } ?: ""
            runTaskAndWait(base, connection, vm.node, post(base, "/api2/json/nodes/" + URLEncoder.encode(vm.node, "UTF-8") + "/" + endpoint + "/" + vm.vmid + "/vzdump", connection, 15000, params))
        }
    }

    private suspend fun postAction(base: String, connection: ProxmoxConnection, vm: ProxmoxVm, action: String) =
        withContext(Dispatchers.IO) {
            val endpoint = if (vm.isQemu) "qemu" else "lxc"
            runTaskAndWait(base, connection, vm.node, post(base, "/api2/json/nodes/${vm.node}/$endpoint/${vm.vmid}/status/$action", connection, 10000))
        }

    private suspend fun runTaskAndWait(
        base: String,
        connection: ProxmoxConnection,
        node: String,
        response: JSONObject
    ) {
        val upid = response.optString("data")
        if (upid.isBlank()) return

        withContext(Dispatchers.IO) {
            repeat(90) {
                val encoded = URLEncoder.encode(upid, "UTF-8")
                val task = request(
                    base,
                    "/api2/json/nodes/${URLEncoder.encode(node, "UTF-8")}/tasks/$encoded/status",
                    connection,
                    10000
                )
                val data = task.optJSONObject("data")
                val status = data?.optString("status").orEmpty()
                val exitStatus = data?.optString("exitstatus").orEmpty()

                if (status == "stopped") {
                    if (exitStatus.isNotBlank() && exitStatus != "OK") {
                        throw IllegalStateException("Proxmox zadatak nije uspio: $exitStatus")
                    }
                    return@withContext
                }

                delay(1000)
            }
            throw IllegalStateException("Proxmox zadatak traje predugo (više od 90 sekundi).")
        }
    }

    private suspend fun post(base: String, path: String, connection: ProxmoxConnection, timeout: Int, formBody: String = ""): JSONObject {
        ensureLocalLogin(base, connection)
        return withContext(Dispatchers.IO) {
        val url = URL(base.trimEnd('/') + path)
        val conn = openConnection(url, base, connection).apply {
            connectTimeout = timeout
            readTimeout = timeout
            requestMethod = "POST"
            doOutput = true
            applyAuth(this, base, connection)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        try {
            if (formBody.isNotBlank()) conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("Proxmox HTTP $code: $body")
            JSONObject(body)
        } finally {
            conn.disconnect()
        }
        }
    }


    private suspend fun requestWrite(base: String, path: String, connection: ProxmoxConnection, method: String, timeout: Int, formBody: String = ""): JSONObject {
        ensureLocalLogin(base, connection)
        return withContext(Dispatchers.IO) {
            val url=URL(base.trimEnd('/')+path)
            val conn=openConnection(url,base,connection).apply {
                connectTimeout=timeout; readTimeout=timeout; requestMethod=method; doOutput=method=="POST" || method=="PUT"
                applyAuth(this,base,connection)
                setRequestProperty("Accept","application/json")
                if (doOutput) setRequestProperty("Content-Type","application/x-www-form-urlencoded")
            }
            try {
                if(formBody.isNotBlank()) conn.outputStream.use{it.write(formBody.toByteArray(Charsets.UTF_8))}
                val code=conn.responseCode
                val stream=if(code in 200..299)conn.inputStream else conn.errorStream
                val body=stream?.bufferedReader()?.use{it.readText()}.orEmpty()
                if(code !in 200..299) throw IllegalStateException("Proxmox HTTP $code: $body")
                JSONObject(body)
            } finally { conn.disconnect() }
        }
    }

    private suspend fun request(
        base: String,
        path: String,
        connection: ProxmoxConnection,
        timeout: Int
    ): JSONObject {
        ensureLocalLogin(base, connection)
        return withContext(Dispatchers.IO) {
        val url = URL(base.trimEnd('/') + path)
        val conn = openConnection(url, base, connection).apply {
            connectTimeout = timeout
            readTimeout = timeout
            requestMethod = "GET"
            applyAuth(this, base, connection)
            setRequestProperty("Accept", "application/json")
        }

        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Proxmox HTTP $code: $body")
            }
            JSONObject(body)
        } finally {
            conn.disconnect()
        }
        }
    }
}