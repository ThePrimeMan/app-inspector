package com.dyary.inspector.core

import java.io.File
import java.io.IOException

data class IntentFilterInfo(
    val actions: List<String>,
    val categories: List<String>,
    /** One map per <data> element: scheme, host, port, path, pathPrefix, pathPattern, mimeType. */
    val data: List<Map<String, String>>,
    val autoVerify: Boolean,
) {
    private fun values(key: String) = data.mapNotNull { it[key] }.distinct()

    /** URIs this filter accepts from a browser. Android combines all <data> elements of a filter. */
    fun deepLinks(): List<String> {
        if ("android.intent.action.VIEW" !in actions || "android.intent.category.BROWSABLE" !in categories) {
            return emptyList()
        }
        val hosts = data.mapNotNull { d -> d["host"]?.let { h -> h + d["port"]?.let { ":$it" }.orEmpty() } }.distinct()
        val paths = values("path") + values("pathPrefix").map { "$it*" } + values("pathPattern")
        return values("scheme").flatMap { scheme ->
            if (hosts.isEmpty()) listOf("$scheme://")
            else hosts.flatMap { host -> paths.ifEmpty { listOf("") }.map { "$scheme://$host$it" } }
        }.take(200)
    }
}

data class Component(
    /** activity, activity-alias, service, receiver or provider */
    val kind: String,
    val name: String,
    /** The effective value; null when it comes from a resource that is not looked up. */
    val exported: Boolean?,
    val exportedDeclared: Boolean,
    val enabled: Boolean?,
    val permission: String?,
    val authorities: String?,
    val targetActivity: String?,
    val filters: List<IntentFilterInfo>,
)

data class ManifestDetail(
    val info: ManifestInfo,
    val minSdk: String,
    val targetSdk: String,
    val maxSdk: String?,
    val debuggable: Boolean,
    val permissions: List<String>,
    val declaredPermissions: List<String>,
    val components: List<Component>,
    val configForSplit: String?,
    val isFeatureSplit: Boolean,
    val splitRequired: Boolean,
    val usesSplits: List<String>,
) {
    fun deepLinks(): List<String> = components.flatMap { c -> c.filters.flatMap { it.deepLinks() } }.distinct()

    fun toMap(): Map<String, Any?> = mapOf(
        "packageName" to info.packageName,
        "versionCode" to info.versionCode,
        "versionName" to info.versionName,
        "split" to info.split,
        "minSdk" to minSdk,
        "targetSdk" to targetSdk,
        "maxSdk" to maxSdk,
        "debuggable" to debuggable,
        "configForSplit" to configForSplit,
        "isFeatureSplit" to isFeatureSplit,
        "splitRequired" to splitRequired,
        "usesSplits" to usesSplits,
        "permissions" to permissions,
        "declaredPermissions" to declaredPermissions,
        "deepLinks" to deepLinks(),
        "components" to components.map { c ->
            mapOf(
                "kind" to c.kind,
                "name" to c.name,
                "exported" to c.exported,
                "exportedDeclared" to c.exportedDeclared,
                "enabled" to c.enabled,
                "permission" to c.permission,
                "authorities" to c.authorities,
                "targetActivity" to c.targetActivity,
                "intentFilters" to c.filters.map {
                    mapOf("actions" to it.actions, "categories" to it.categories, "data" to it.data, "autoVerify" to it.autoVerify)
                },
            )
        },
    )

    /** Plain text for the screen. */
    fun describe(): String = buildString {
        appendLine("minSdk $minSdk · targetSdk $targetSdk" + maxSdk?.let { " · maxSdk $it" }.orEmpty())
        if (debuggable) appendLine("DEBUGGABLE")
        if (splitRequired) appendLine("Needs split APKs")
        usesSplits.forEach { appendLine("Uses split: $it") }
        fun section(title: String, lines: List<String>) {
            if (lines.isEmpty()) return
            appendLine().appendLine("$title (${lines.size})")
            lines.forEach { appendLine(it) }
        }
        section("Permissions", permissions)
        section("Declared permissions", declaredPermissions)
        section("Deep links", deepLinks())
        listOf(
            "activity" to "Activities", "activity-alias" to "Activity aliases", "service" to "Services",
            "receiver" to "Receivers", "provider" to "Providers",
        ).forEach { (kind, title) ->
            section(title, components.filter { it.kind == kind }.map { c ->
                buildString {
                    append(c.name)
                    append("\n  exported=").append(c.exported ?: "resource")
                    if (!c.exportedDeclared) append(" (default)")
                    if (c.enabled == false) append(" · disabled")
                    c.permission?.let { append("\n  permission=").append(it) }
                    c.authorities?.let { append("\n  authorities=").append(it) }
                    c.targetActivity?.let { append("\n  target=").append(it) }
                    c.filters.forEach { f ->
                        append("\n  filter: ").append((f.actions + f.categories).joinToString { it.substringAfterLast('.') })
                        f.data.forEach { d -> append("\n    ").append(d.entries.joinToString { "${it.key}=${it.value}" }) }
                        if (f.autoVerify) append("\n    autoVerify")
                    }
                }
            })
        }
    }.trim()
}

private val COMPONENT_KINDS = setOf("activity", "activity-alias", "service", "receiver", "provider")
private val DATA_KEYS = listOf("scheme", "host", "port", "path", "pathPrefix", "pathPattern", "mimeType")

fun decodeManifest(apk: File): ManifestDetail =
    decodeManifest(readManifestBytes(apk) ?: throw IOException("No AndroidManifest.xml"))

fun decodeManifest(bytes: ByteArray): ManifestDetail {
    val root = parseBinaryXml(bytes)
    val info = manifestInfo(root)
    val usesSdk = root.all("uses-sdk").lastOrNull()
    val minSdk = usesSdk?.string("minSdkVersion") ?: "1"
    val targetSdk = usesSdk?.string("targetSdkVersion") ?: minSdk
    val application = root.all("application").firstOrNull()

    fun fullName(name: String) = when {
        name.startsWith(".") -> info.packageName + name
        '.' !in name && !name.startsWith("@") -> "${info.packageName}.$name"
        else -> name
    }

    val components = application?.children.orEmpty().filter { it.name in COMPONENT_KINDS }.map { node ->
        val filters = node.all("intent-filter").map { filter ->
            IntentFilterInfo(
                actions = filter.all("action").mapNotNull { it.string("name") },
                categories = filter.all("category").mapNotNull { it.string("name") },
                data = filter.all("data").map { data ->
                    DATA_KEYS.mapNotNull { key -> data.string(key)?.let { key to it } }.toMap()
                },
                autoVerify = filter.boolean("autoVerify") == true,
            )
        }
        val declared = "exported" in node.attributes
        // Defaults when the attribute is missing: filters export a component; providers only before SDK 17.
        val fallback = if (node.name == "provider") (targetSdk.toIntOrNull() ?: 17) < 17 else filters.isNotEmpty()
        Component(
            kind = node.name,
            name = fullName(node.string("name").orEmpty()),
            exported = if (declared) node.boolean("exported") else fallback,
            exportedDeclared = declared,
            enabled = if ("enabled" in node.attributes) node.boolean("enabled") else true,
            permission = node.string("permission")
                ?: listOfNotNull(node.string("readPermission"), node.string("writePermission")).distinct()
                    .joinToString().ifEmpty { null }
                ?: application?.string("permission"),
            authorities = node.string("authorities"),
            targetActivity = node.string("targetActivity")?.let(::fullName),
            filters = filters,
        )
    }

    return ManifestDetail(
        info = info,
        minSdk = minSdk,
        targetSdk = targetSdk,
        maxSdk = usesSdk?.string("maxSdkVersion"),
        debuggable = application?.boolean("debuggable") == true,
        permissions = (root.all("uses-permission") + root.all("uses-permission-sdk-23"))
            .mapNotNull { it.string("name") }.distinct().sorted(),
        declaredPermissions = root.all("permission").mapNotNull { it.string("name") }.sorted(),
        components = components,
        configForSplit = root.string("configForSplit")?.takeIf { it.isNotEmpty() },
        isFeatureSplit = root.boolean("isFeatureSplit") == true,
        splitRequired = root.boolean("isSplitRequired") == true ||
            application?.boolean("isSplitRequired") == true || root.string("requiredSplitTypes")?.isNotEmpty() == true,
        usesSplits = application?.all("uses-split").orEmpty().mapNotNull { it.string("name") } +
            root.all("uses-split").mapNotNull { it.string("name") },
    )
}
