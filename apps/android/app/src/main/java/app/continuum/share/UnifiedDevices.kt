package app.continuum.share

/**
 * كل جهاز شفناه، في قايمة واحدة، مهما كانت اللهجة اللي شافته.
 *
 * المشكلة اللي بيحلها: القايمة كانت بتتبني من `node.devicesJson()` + أجهزة
 * الواي فاي مباشر بس، وأجهزة Quick Share كانت بتعيش في قايمة تانية جوه
 * [QuickShareBrowser] ومش بتوصل للإرسال خالص. يعني المستخدم بيشوف جهازين
 * لنفس الموبايل، أو ما بيشوفهوش أصلًا.
 *
 * قاعدة الدمج: **هوية ثابتة، مش الاسم**. الترتيب:
 *  ١. معرّف النواة (مشتق من المفتاح العام) — أقوى هوية.
 *  ٢. معرّف Quick Share (endpointId) — ثابت للجهاز.
 *  ٣. **مجموع** العناوين اللي نعرفها للصف (عناوين النواة + عنوان Quick Share +
 *     عنوان الواي فاي مباشر) — مش عنوان واحد: نفس الموبايل بيتشاف على
 *     `192.168.1.x` من الواي فاي وعلى `192.168.49.x` من الواي فاي مباشر،
 *     ومطابقة عنوان واحد كانت بتخلي الجهاز يبان مرتين.
 *  ٤. اسم الجهاز (اسم إعلان التطبيق أو اسم نظام أندرويد) لما يتطابقوا.
 *  ٥. آخر حل: لو فيه **صف واحد بس** لجهاز من تطبيقنا، صف الواي فاي مباشر
 *     بيتطوى عليه. لو فيه أكتر من واحد مانطويش — التخمين هنا بيوصّل الملف
 *     لجهاز غلط.
 *
 * الدمج **بيضيف** بروتوكول لصف موجود، وما بيشيلش ولا بيغيّر بروتوكول شغال:
 * لو جهاز مربوط بالنواة، النواة هي اللي بتبعت له زي ما هي.
 */
object UnifiedDevices {

    fun merge(
        core: List<Device>,
        quickShare: List<QuickShareBrowser.Peer>,
        wifiDirect: List<P2pPeer>,
        linkedPeerAddress: String?,
        groupOwnerAddress: String?,
        groupFormed: Boolean,
        isGroupOwner: Boolean,
    ): List<Device> {
        val rows = core.map { d ->
            val protos = buildSet {
                add(Proto.CORE)
                if (d.localsend) add(Proto.LOCAL_SEND)
            }
            d.copy(protocols = protos)
        }.toMutableList()

        // ---- Quick Share ----
        for (peer in quickShare) {
            if (peer.host.isBlank() || peer.endpointId.isBlank()) continue
            val at = rows.indexOfFirst { row -> row.matchesQuickShare(peer) }
            if (at >= 0) {
                rows[at] = rows[at].copy(
                    protocols = rows[at].protocols + Proto.QUICK_SHARE,
                    qsEndpointId = peer.endpointId,
                    qsHost = peer.host,
                    qsPort = peer.port,
                    qsName = peer.name,
                )
            } else {
                rows += Device(
                    deviceId = QS_PREFIX + peer.endpointId,
                    alias = peer.name.ifBlank { peer.host },
                    presence = "online-nearby",
                    paired = false,
                    endpoints = emptyList(),
                    lastSeen = null,
                    via = "quickshare",
                    localsend = false,
                    protocols = setOf(Proto.QUICK_SHARE),
                    qsEndpointId = peer.endpointId,
                    qsHost = peer.host,
                    qsPort = peer.port,
                    qsName = peer.name,
                )
            }
        }

        // ---- Wi-Fi Direct ----
        // نفس قواعد الكود القديم بالحرف: الصف اللي ليه جهاز نواة على نفس العنوان
        // بيتشال، ومجموعة إحنا الـowner فيها ما بتضيفش صفوف.
        val ownerInCore = groupOwnerAddress != null &&
            rows.any { row -> row.addresses().contains(groupOwnerAddress.trim()) }
        val skipWifiDirect = (groupFormed && isGroupOwner) || (ownerInCore && !isGroupOwner)
        if (!skipWifiDirect) {
            for (peer in wifiDirect) {
                if (!peer.available || peer.address.isBlank()) continue
                if (peer.address == linkedPeerAddress) continue
                val sameAddress = rows.indexOfFirst { it.p2pAddress == peer.address }
                if (sameAddress >= 0) {
                    rows[sameAddress] =
                        rows[sameAddress].copy(protocols = rows[sameAddress].protocols + Proto.WIFI_DIRECT)
                    continue
                }
                val byName = rows.indexOfFirst { it.samePhone(peer.name) }
                val foldAt = if (byName >= 0) byName else onlyCandidate(rows)
                if (foldAt >= 0) {
                    // نفس الموبايل: بنضيف الطريق بدل ما نضيف صف تاني.
                    rows[foldAt] = rows[foldAt].copy(
                        protocols = rows[foldAt].protocols + Proto.WIFI_DIRECT,
                        p2pAddress = peer.address,
                    )
                } else {
                    rows += Device(
                        deviceId = Device.P2P_TARGET_PREFIX + peer.address,
                        alias = peer.name.ifBlank { peer.address },
                        presence = "nearby-unpaired",
                        paired = false,
                        endpoints = emptyList(),
                        lastSeen = null,
                        via = "wifidirect",
                        localsend = false,
                        p2pAddress = peer.address,
                        protocols = setOf(Proto.WIFI_DIRECT),
                    )
                }
            }
        }

        // الأقرب الأول: اللي له بروتوكول جاهز للإرسال، وبعده المربوط، وبعده الاسم.
        return rows.sortedWith(
            compareByDescending<Device> { it.sendTarget != null }
                .thenByDescending { it.paired }
                .thenBy { it.alias.lowercase() }
        )
    }

    /** كل العناوين اللي بتربط الصف بجهاز واحد، بأي لهجة اتشاف بيها. */
    private fun Device.addresses(): Set<String> = buildSet {
        endpoints.forEach { add(it.substringBeforeLast(':', it).trim()) }
        qsHost?.let { add(it.trim()) }
        p2pAddress?.let { add(it.trim()) }
    }

    private fun Device.matchesQuickShare(peer: QuickShareBrowser.Peer): Boolean {
        if (qsEndpointId != null && qsEndpointId == peer.endpointId) return true
        return peer.host.trim() in addresses()
    }

    /** نفس الجهاز بالاسم: اسم إعلان التطبيق أو اسم نظام أندرويد اللي بيعلنه الواي فاي مباشر. */
    private fun Device.samePhone(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        if (alias.trim().equals(n, ignoreCase = true)) return true
        return qsName?.trim()?.equals(n, ignoreCase = true) == true
    }

    /**
     * الصف الوحيد اللي ممكن يكون هو نفس الجهاز: صف واحد بس لجهاز من تطبيقنا
     * ومالوش عنوان واي فاي مباشر لسه. المستخدم ممكن يسمّي التطبيق حاجة ويسمّي
     * الموبايل حاجة تانية، فالاسم ما بيلاقيش حاجة — والصف الوحيد هو اللي بيمنع
     * نفس الموبايل إنه يبان مرتين في الحالة دي.
     */
    private fun onlyCandidate(rows: List<Device>): Int {
        val ours = rows.indices.filter { i ->
            val r = rows[i]
            r.p2pAddress == null && (r.qsEndpointId != null || r.paired || r.localsend)
        }
        return if (ours.size == 1) ours[0] else -1
    }

    const val QS_PREFIX = "qs:"
}

/** بروتوكولات الوصول — الصف الواحد ممكن يكون له أكتر من واحد. */
enum class Proto(val key: String) {
    CORE("core"),
    LOCAL_SEND("localsend"),
    QUICK_SHARE("quickshare"),
    WIFI_DIRECT("wifidirect"),
}
