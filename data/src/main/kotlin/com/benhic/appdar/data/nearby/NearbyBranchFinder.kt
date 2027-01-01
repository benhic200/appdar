package com.benhic.appdar.data.nearby

import android.content.Context
import android.net.Uri
import android.util.Log
import com.benhic.appdar.data.local.BranchLocation
import com.benhic.appdar.data.local.BranchLocationDao
import com.benhic.appdar.data.local.BusinessAppMappingDao
import com.benhic.appdar.data.local.settings.RegionPreference
import com.benhic.appdar.data.local.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.*

/**
 * Finds the nearest branch of each business chain to the user's current location.
 *
 * ## Region-aware data
 * Branches are downloaded by geographic region (UK or US) using bounding boxes.
 * UK-only brands (Tesco, Greggs, etc.) have no entries in the US download and are
 * automatically hidden when the user is in the US — and vice versa.
 * Global brands (McDonald's, Starbucks, etc.) appear in both regions.
 *
 * ## How it works
 * On first launch, a single Overpass query downloads ALL branches for the current region
 * and stores them in the [BranchLocationDao] Room table. Nearest-branch lookups are then
 * instant local maths with no network call needed when the user moves.
 * After 30 days the data refreshes silently in the background.
 */
@Singleton
class NearbyBranchFinder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: BusinessAppMappingDao,
    private val branchLocationDao: BranchLocationDao,
    private val settingsRepository: SettingsRepository
) {
    // ── Region ───────────────────────────────────────────────────────────────

    enum class Region(val displayName: String, val bbox: String) {
        UK("UK",          "49.5,-11.0,61.0,2.0"),
        US("US",          "24.0,-125.0,49.5,-66.0"),
        AU("Australia",   "-43.6,113.3,-10.0,153.6"),
        NZ("New Zealand", "-47.4,166.4,-34.4,178.6"),
        UNKNOWN("Unknown", "49.5,-11.0,61.0,2.0")   // fallback to UK/IE bbox
    }

    fun detectRegion(lat: Double, lon: Double): Region = when {
        lat in 49.5..61.0  && lon in -11.0..2.0     -> Region.UK
        lat in 24.0..49.5  && lon in -125.0..-66.0  -> Region.US
        lat in -43.6..-10.0 && lon in 113.3..153.6  -> Region.AU
        lat in -47.4..-34.4 && lon in 166.4..178.6  -> Region.NZ
        else -> Region.UNKNOWN
    }

    /**
     * Returns the last GPS-detected region stored in SharedPreferences,
     * or UNKNOWN if never detected. Used to seed UI before location resolves.
     */
    fun lastKnownRegion(): Region {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREF_LAST_REGION, null)
        return Region.values().firstOrNull { it.name == name } ?: Region.UNKNOWN
    }

    /**
     * Returns the effective region to use for downloads and filtering.
     * If the user has pinned a region in Settings, that takes priority over GPS detection.
     */
    suspend fun resolveRegion(userLat: Double, userLon: Double): Region {
        return when (settingsRepository.getCurrentPreferences().regionPreference) {
            RegionPreference.UK   -> Region.UK
            RegionPreference.US   -> Region.US
            RegionPreference.AU   -> Region.AU
            RegionPreference.NZ   -> Region.NZ
            RegionPreference.AUTO -> detectRegion(userLat, userLon)
        }
    }

    companion object {
        private const val TAG = "NearbyBranchFinder"

        /** Overpass endpoints tried in order. On 429 the next mirror is used automatically. */
        private val OVERPASS_ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
        )

        /** How long to keep the downloaded branch database before re-fetching. */
        private const val BRANCH_DB_TTL_MS = 30 * 24 * 60 * 60 * 1000L  // 30 days

        /** After receiving HTTP 429/503, skip Overpass for this long before trying again. */
        private const val OVERPASS_BACKOFF_MS = 10 * 60 * 1000L  // 10 minutes

        /** Number of brands per Overpass query group — ~5 groups for the default brand set. */
        private const val DOWNLOAD_GROUP_SIZE = 12

        /**
         * Increment whenever the brand list changes in a way that existing users should re-download
         * (e.g. Irish brands added in v1.120, regional UK/US split in v1.115).
         * Old installs store 0 (key absent), so any value > 0 triggers a one-time wipe + re-download.
         */
        private const val BRAND_DB_VERSION = 6  // v6: US/AU/NZ brand expansion + NZ Countdown→Woolworths NZ fix

        private const val PREFS = "NearbyBranchCache"
        private const val PREF_BRAND_DB_VERSION = "brand_db_version"

        /** Per-region download timestamps, e.g. "branch_db_downloaded_at_UK" */
        private fun prefKeyForRegion(region: Region) = "branch_db_downloaded_at_${region.name}"

        /** Last region the user was detected in — triggers a download when they cross a border. */
        private const val PREF_LAST_REGION = "last_region"

        // ── Brand tags ───────────────────────────────────────────────────────
        // Brands are tagged by the regions they're relevant to.
        // The bbox download automatically filters:
        //   • UK bbox  → only returns UK/GLOBAL branches → US-only brands show nothing
        //   • US bbox  → only returns US/GLOBAL branches → UK-only brands show nothing
        // No manual hiding logic needed in the UI.

        /**
         * UK + Ireland brands. Some of these also appear in US_BRANDS — those are
         * UK+US brands (e.g. Costco, Shake Shack). The filter uses UK_BRAND_NAMES
         * which is UK_BRANDS minus US_BRANDS, so only truly UK-only brands are
         * hidden from US users.
         */
        private val UK_BRANDS = mapOf(
            // ── UK supermarkets ──────────────────────────────────────────────
            "Tesco"          to "Tesco",
            "Sainsbury's"    to "Sainsbury's",
            "Asda"           to "Asda",
            "Morrisons"      to "Morrisons",
            "Aldi"           to "Aldi",
            "Lidl"           to "Lidl",
            "Waitrose"       to "Waitrose",
            "M&S"            to "Marks & Spencer",
            "Iceland"        to "Iceland",
            "Co-op"          to "Co-op",
            "Spar"           to "Spar",
            "Londis"         to "Londis",
            "Primark"        to "Primark",
            // ── Irish supermarkets & convenience ─────────────────────────────
            "SuperValu"      to "SuperValu",
            "Centra"         to "Centra",
            "Dunnes Stores"  to "Dunnes Stores",
            "Penneys"        to "Penneys",
            "Circle K"       to "Circle K",
            "Applegreen"     to "Applegreen",
            // ── UK coffee & food ─────────────────────────────────────────────
            "Costa Coffee"   to "Costa Coffee",
            "Caffè Nero"     to "Caffè Nero",
            "Pret A Manger"  to "Pret A Manger",
            "Greggs"         to "Greggs",
            "Nando's"        to "Nando's",
            "Five Guys"      to "Five Guys",
            "Wagamama"       to "wagamama",
            "Papa John's"    to "Papa John's",
            "Leon"           to "LEON",
            "Wetherspoons"   to "Wetherspoon",
            "Pizza Express"  to "Pizza Express",
            "Zizzi"          to "Zizzi",
            "Yo! Sushi"      to "Yo! Sushi",
            "TGI Fridays"    to "TGI Friday's",
            // ── UK retail & travel ───────────────────────────────────────────
            "Boots"          to "Boots",
            "Superdrug"      to "Superdrug",
            "WHSmith"        to "WH Smith",
            "Argos"          to "Argos",
            "Next"           to "Next",
            "JD Sports"      to "JD Sports",
            "Sports Direct"  to "Sports Direct",
            "Currys"         to "Currys",
            "Odeon"          to "Odeon",
            "Vue"            to "Vue",
            "Cineworld"      to "Cineworld",
            "Premier Inn"    to "Premier Inn",
            "Travelodge"     to "Travelodge",
            // ── US-origin brands with UK presence ────────────────────────────
            "Costco"         to "Costco",
            "Taco Bell"      to "Taco Bell",
            "Chipotle"       to "Chipotle",
            "Chick-fil-A"    to "Chick-fil-A",
            "Dunkin'"        to "Dunkin'",
            "Shake Shack"    to "Shake Shack"
        )

        /**
         * US brands. Some of these also appear in UK_BRANDS — those are UK+US brands.
         * The filter uses US_BRAND_NAMES which is US_BRANDS minus UK_BRANDS, so only
         * truly US-only brands are hidden from UK users.
         */
        private val US_BRANDS = mapOf(
            // ── US supermarkets & grocery ─────────────────────────────────────
            "Walmart"        to "Walmart",
            "Target"         to "Target",
            "Kroger"         to "Kroger",
            "Safeway"        to "Safeway",
            "Albertsons"     to "Albertsons",
            "Publix"         to "Publix",
            "Whole Foods"    to "Whole Foods Market",
            "Trader Joe's"   to "Trader Joe's",
            // ── US pharmacy ──────────────────────────────────────────────────
            "Walgreens"      to "Walgreens",
            "CVS"            to "CVS",
            "Rite Aid"       to "Rite Aid",
            // ── US fast food & casual dining ──────────────────────────────────
            "Wendy's"        to "Wendy's",
            "Panera Bread"   to "Panera Bread",
            "Popeyes"        to "Popeyes",
            "Sonic"          to "SONIC Drive-In",
            "Dairy Queen"    to "Dairy Queen",
            "Jack in the Box" to "Jack in the Box",
            "Panda Express"  to "Panda Express",
            "Arby's"         to "Arby's",
            "Wingstop"       to "Wingstop",
            // ── US coffee ────────────────────────────────────────────────────
            "Dutch Bros"     to "Dutch Bros",
            // ── US retail & home improvement ──────────────────────────────────
            "Best Buy"       to "Best Buy",
            "Home Depot"     to "The Home Depot",
            "Lowe's"         to "Lowe's",
            "Dollar General" to "Dollar General",
            "Dollar Tree"    to "Dollar Tree",
            "GameStop"       to "GameStop",
            "Ulta Beauty"    to "Ulta Beauty",
            // ── US entertainment ──────────────────────────────────────────────
            "AMC Theatres"   to "AMC Theatres",
            "Regal"          to "Regal",
            // ── US fitness ───────────────────────────────────────────────────
            "Planet Fitness" to "Planet Fitness",
            // ── US-origin brands also present in UK ───────────────────────────
            "Costco"         to "Costco",
            "Taco Bell"      to "Taco Bell",
            "Chipotle"       to "Chipotle",
            "Chick-fil-A"    to "Chick-fil-A",
            "Dunkin'"        to "Dunkin'",
            "Shake Shack"    to "Shake Shack"
        )

        /**
         * Global brands — present in both UK and US bbox results.
         * A single entry covers both regions; no "(US)" duplicate needed.
         */
        private val GLOBAL_BRANDS = mapOf(
            "McDonald's"     to "McDonald's",
            "Burger King"    to "Burger King",
            "KFC"            to "KFC",
            "Subway"         to "Subway",
            "Starbucks"      to "Starbucks",
            "Pizza Hut"      to "Pizza Hut",
            "Domino's"       to "Domino's",
            "IKEA"           to "IKEA",
            "Hilton"         to "Hilton",
            "Marriott"       to "Marriott",
            "Holiday Inn"    to "Holiday Inn",
            "BP"             to "BP",
            "Shell"          to "Shell"
        )

        /**
         * Australia brands. Some may also appear in NZ_BRANDS (e.g. Bunnings).
         * Note: package names should be verified against the AU Play Store.
         */
        private val AU_BRANDS = mapOf(
            // ── AU supermarkets & grocery ─────────────────────────────────────
            "Woolworths"         to "Woolworths",
            "Coles"              to "Coles",
            "Aldi"               to "Aldi",
            "Costco"             to "Costco",
            // ── AU pharmacy ──────────────────────────────────────────────────
            "Chemist Warehouse"  to "Chemist Warehouse",
            "Priceline"          to "Priceline",
            // ── AU fast food ─────────────────────────────────────────────────
            "Hungry Jack's"      to "Hungry Jack's",
            "Red Rooster"        to "Red Rooster",
            // ── AU coffee ────────────────────────────────────────────────────
            "The Coffee Club"    to "The Coffee Club",
            // ── AU retail & home ─────────────────────────────────────────────
            "Dan Murphy's"       to "Dan Murphy's",
            "JB Hi-Fi"           to "JB Hi-Fi",
            "Harvey Norman"      to "Harvey Norman",
            "Kmart"              to "Kmart",
            "Big W"              to "Big W",
            "Bunnings"           to "Bunnings",
            "Officeworks"        to "Officeworks",
            "Myer"               to "Myer",
            // ── AU fuel & convenience ─────────────────────────────────────────
            "7-Eleven"           to "7-Eleven",
            // ── AU entertainment ─────────────────────────────────────────────
            "Event Cinemas"      to "Event Cinemas",
            "Hoyts"              to "Hoyts"
        )

        /**
         * New Zealand brands. Some may also appear in AU_BRANDS (e.g. Bunnings).
         * Note: package names should be verified against the NZ Play Store.
         */
        private val NZ_BRANDS = mapOf(
            // ── NZ supermarkets ──────────────────────────────────────────────
            "Woolworths NZ"      to "Countdown",     // Countdown rebranded to Woolworths NZ; OSM tag still "Countdown"
            "New World"          to "New World",
            "Pak'nSave"          to "Pak'nSave",
            // ── NZ retail & home ─────────────────────────────────────────────
            "The Warehouse"      to "The Warehouse",
            "Farmers"            to "Farmers",
            "Noel Leeming"       to "Noel Leeming",
            "Briscoes"           to "Briscoes",
            "Harvey Norman"      to "Harvey Norman",
            "Kmart"              to "Kmart",
            "Bunnings"           to "Bunnings",
            "Mitre 10"           to "Mitre 10",
            // ── NZ fuel ──────────────────────────────────────────────────────
            "Z"                  to "Z",
            // ── NZ fast food ─────────────────────────────────────────────────
            "BurgerFuel"         to "Burger Fuel",   // OSM tag uses space
            "Hell Pizza"         to "Hell Pizza"
        )

        /**
         * All brand tags combined — used for DB seeding and validation lookups.
         */
        val BRAND_TAGS: Map<String, String> = UK_BRANDS + US_BRANDS + AU_BRANDS + NZ_BRANDS + GLOBAL_BRANDS

        /** Brand tags relevant to a specific region, combined with global brands.
         *  Limits Overpass queries to only the brands that make sense for the current
         *  region — avoids querying AU/NZ brands for UK users and vice versa. */
        fun brandsForRegion(region: Region): Map<String, String> = when (region) {
            Region.UK, Region.UNKNOWN -> UK_BRANDS + GLOBAL_BRANDS
            Region.US                  -> US_BRANDS + GLOBAL_BRANDS
            Region.AU                  -> AU_BRANDS + GLOBAL_BRANDS
            Region.NZ                  -> NZ_BRANDS + GLOBAL_BRANDS
        }

    }

    /**
     * Shared state observed by all screens.
     * [statusMessage] is non-null only during the one-time regional data download.
     * [downloadProgress] is non-null while chunked group downloads are in progress;
     * the pair is (completedGroups, totalGroups).
     */
    data class BranchFetch(
        val branches: Map<String, Pair<Double, Double>> = emptyMap(),
        val isLoading: Boolean = false,
        val isOffline: Boolean = false,
        val statusMessage: String? = null,
        val downloadProgress: Pair<Int, Int>? = null
    )

    private val _fetchState = MutableStateFlow(BranchFetch())
    val fetchState: StateFlow<BranchFetch> = _fetchState.asStateFlow()

    // A bounded, private, persistent diagnostic log. Never record coordinates, app lists,
    // device IDs, request URLs, credentials or raw server responses.
    private val diagnosticPrefs = context.getSharedPreferences("map_diagnostics", Context.MODE_PRIVATE)
    private val diagnosticLock = Any()
    private val _diagnostics = MutableStateFlow(diagnosticPrefs.getString("events", "") ?: "")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    private fun recordDiagnostic(message: String) = synchronized(diagnosticLock) {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
            .format(java.util.Date())
        val events = (_diagnostics.value.lineSequence().filter { it.isNotBlank() }.toList() +
            "$time  $message").takeLast(80).joinToString("\n")
        diagnosticPrefs.edit().putString("events", events).apply()
        _diagnostics.value = events
    }

    /** Widget events use the same bounded local log, with no widget IDs or coordinates. */
    fun recordWidgetDiagnostic(message: String) {
        recordDiagnostic("Widget: $message")
    }

    fun clearDiagnostics() = synchronized(diagnosticLock) {
        diagnosticPrefs.edit().remove("events").apply()
        _diagnostics.value = ""
    }

    private fun recordSource(region: Region, source: String) {
        diagnosticPrefs.edit().putString("source_${region.name}", source).apply()
    }

    suspend fun diagnosticsSummary(): String = withContext(Dispatchers.IO) {
        val assets = context.assets.list("branch-packs")?.toSet().orEmpty()
        val reports = mutableListOf<String>()
        // regionCount is a suspend Room query. Use a coroutine-compatible loop,
        // rather than the non-suspending transform of joinToString.
        for (region in listOf(Region.UK, Region.US, Region.AU, Region.NZ)) {
            val packed = when {
                "${region.name}.json.gz" in assets -> "bundled gzip"
                "${region.name}.json" in assets -> "bundled JSON"
                else -> "no bundled pack"
            }
            val count = regionCount(region)
            val source = diagnosticPrefs.getString("source_${region.name}", null)
                ?: if (count > 0) "source not recorded (existing cache)" else "not imported"
            reports.add("${region.name}: $packed | $count cached | $source")
        }
        reports.joinToString("\n")
    }

    fun reportInitialLocation(available: Boolean?) {
        when (available) {
            null -> {
                _fetchState.update { it.copy(isLoading = true, statusMessage = "Acquiring your location…") }
                recordDiagnostic("Acquiring device location")
            }
            true -> {
                _fetchState.update { it.copy(statusMessage = "Preparing nearby app data…") }
                recordDiagnostic("Location acquired")
            }
            false -> {
                _fetchState.update { it.copy(isLoading = false, statusMessage = null) }
                recordDiagnostic("Location unavailable")
            }
        }
    }

    /** Serialises the Overpass download so concurrent callers don't double-fetch. */
    private val downloadMutex = Mutex()
    private val seedMutex = Mutex()
    private val queuedRegions = java.util.concurrent.ConcurrentHashMap.newKeySet<Region>()
    private val attemptedSeeds = mutableSetOf<Region>()
    private fun Region.canonical() = if (this == Region.UNKNOWN) Region.UK else this
    private fun Region.bounds() = bbox.split(",").map { it.trim().toDouble() }
    private suspend fun regionCount(region: Region): Int {
        val (south, west, north, east) = region.bounds()
        return branchLocationDao.countByBbox(south, north, west, east)
    }

    suspend fun hasLocalData(lat: Double, lon: Double): Boolean =
        regionCount(resolveRegion(lat, lon).canonical()) > 0

    /**
     * Optional distributable country pack, one APK for all regions. Import only into an
     * empty region, never replace live user data. No network is needed to read an asset.
     */
    private suspend fun importSeedIfNeeded(region: Region) = seedMutex.withLock {
        if (regionCount(region) > 0 || !attemptedSeeds.add(region)) return@withLock
        _fetchState.update { it.copy(isLoading = true, statusMessage = "Checking ${region.displayName} starter pack…", downloadProgress = null) }
        withContext(Dispatchers.IO) {
            try {
                // GitHub produces compressed packs; locally built releases may contain the
                // same JSON schema uncompressed. Prefer gzip when both are present.
                val compressed = try {
                    context.assets.open("branch-packs/${region.name}.json.gz")
                } catch (_: java.io.FileNotFoundException) {
                    null
                }
                val fileType = if (compressed != null) "gzip" else "JSON"
                _fetchState.update { it.copy(statusMessage = "Importing preloaded ${region.displayName} locations…") }
                recordDiagnostic("${region.name}: opening bundled $fileType pack")
                val pack = if (compressed != null) {
                    compressed.use { input ->
                        java.util.zip.GZIPInputStream(input).bufferedReader().use { reader ->
                            JSONObject(reader.readText())
                        }
                    }
                } else {
                    context.assets.open("branch-packs/${region.name}.json").bufferedReader().use { reader ->
                        JSONObject(reader.readText())
                    }
                }
                require(pack.getString("region") == region.name)
                require(pack.getInt("brandDbVersion") == BRAND_DB_VERSION)
                val timestamp = pack.getLong("generatedAt")
                require(timestamp in 1..System.currentTimeMillis())
                val rows = pack.getJSONArray("branches")
                val allowed = brandsForRegion(region).values.toSet()
                val (south, west, north, east) = region.bounds()
                val locations = (0 until rows.length()).map { index ->
                    val row = rows.getJSONArray(index)
                    val tag = row.getString(0)
                    val lat = row.getDouble(1)
                    val lon = row.getDouble(2)
                    require(tag in allowed && lat in south..north && lon in west..east)
                    BranchLocation(brandTag = tag, lat = lat, lon = lon)
                }
                require(locations.isNotEmpty())
                if (regionCount(region) == 0) {
                    _fetchState.update { it.copy(statusMessage = "Saving ${locations.size} preloaded locations…") }
                    recordDiagnostic("${region.name}: validated ${locations.size} bundled locations; saving to local database")
                    branchLocationDao.replaceRegion(south, north, west, east, locations)
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong(prefKeyForRegion(region), timestamp).apply()
                    Log.i(TAG, "Imported ${region.name} starter pack: ${locations.size} branches")
                    recordSource(region, "preloaded $fileType pack")
                    recordDiagnostic("${region.name}: PRELOADED PACK IMPORT SUCCESS — ${locations.size} locations; no download needed")
                    _fetchState.update { it.copy(statusMessage = "Preloaded ${region.displayName} data imported") }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                attemptedSeeds.remove(region)
                recordDiagnostic("${region.name}: starter pack import cancelled")
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "Starter pack unavailable for ${region.name}: ${e.message}")
                recordDiagnostic("${region.name}: bundled pack unavailable or invalid (${e.javaClass.simpleName}); will use network if available")
                _fetchState.update { it.copy(statusMessage = "Starter pack unavailable; checking network…") }
            }
        }
    }

    private fun queueRefresh(region: Region) {
        if (!queuedRegions.add(region)) return
        backgroundScope.launch {
            try { ensureBranchDbPopulated(region, background = true) }
            finally { queuedRegions.remove(region) }
        }
    }

    /** Background scope for silent refreshes that must not block the caller. */
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** System.currentTimeMillis() until which Overpass calls should be skipped (after 429/503). */
    @Volatile private var overpassBackoffUntilMs = 0L

    /** Remaining server cooldown; retrying during this period cannot start a request. */
    fun downloadRetryDelayMs(): Long =
        (overpassBackoffUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    fun downloadFailureMessage(): String {
        val delay = downloadRetryDelayMs()
        return when {
            delay > 0 -> "Map server temporarily unavailable. Try again in about ${(delay + 59_999L) / 60_000L} min."
            !isNetworkAvailable() -> "No network access. Check your connection and Appdar's Network permission, then tap Retry."
            else -> "Could not download location data. Try again later or continue setup."
        }
    }

    /** OkHttp client for large bulk downloads (long read timeout to match Overpass timeout:300). */
    private val bulkClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(360, TimeUnit.SECONDS)   // 300s Overpass server timeout + 60s transfer headroom
        .build()

    /** OkHttp client for quick validation and single-brand queries. */
    private val quickClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Reads the nearest branch per brand from the local DB **without triggering any network call**.
     * Returns an empty map if the DB has not been populated yet.
     *
     * Use this from the widget — downloads are the app's job, not the widget's.
     */
    suspend fun getLocalNearestBranches(
        userLat: Double,
        userLon: Double
    ): Map<String, Pair<Double, Double>> {
        val region = resolveRegion(userLat, userLon).canonical()
        // Widgets only read existing data — importing large assets is the app's job.
        if (regionCount(region) == 0) return emptyMap()
        return withContext(Dispatchers.Default) { calculateNearestFromLocalDb(userLat, userLon, region, publish = false) }
    }

    /** Call before launching [findNearestBranches] so collectors see isLoading = true immediately. */
    fun markLoading() {
        _fetchState.update { it.copy(isLoading = true) }
    }

    /**
     * Clears the TTL for the given region so the next call re-downloads branch data.
     * If no region is given, clears all regions.
     */
    fun clearCache(region: Region? = null) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (region != null) {
            prefs.remove(prefKeyForRegion(region))
            Log.d(TAG, "Branch DB TTL cleared for ${region.displayName}")
        } else {
            Region.values().forEach { prefs.remove(prefKeyForRegion(it)) }
            Log.d(TAG, "Branch DB TTL cleared for all regions")
        }
        prefs.apply()
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * Returns a map of businessName → (latitude, longitude) of the nearest branch.
     *
     * - **First launch / new region:** downloads all branches for the current region, then returns.
     * - **Normal use (DB fresh for this region):** instant local calculation, no network.
     * - **After 30-day TTL:** returns existing results immediately, refreshes silently in background.
     * - **Region change:** serves the selected region's starter pack or cached data, or downloads it if missing.
     */
    suspend fun findNearestBranches(
        userLat: Double,
        userLon: Double
    ): Map<String, Pair<Double, Double>> {
        val currentRegion = resolveRegion(userLat, userLon).canonical()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedVersion = prefs.getInt(PREF_BRAND_DB_VERSION, 0)
        if (storedVersion < BRAND_DB_VERSION) {
            val edit = prefs.edit()
            Region.values().forEach { edit.remove(prefKeyForRegion(it)) }
            edit.putInt(PREF_BRAND_DB_VERSION, BRAND_DB_VERSION).apply()
        }

        importSeedIfNeeded(currentRegion)
        if (regionCount(currentRegion) == 0) {
            ensureBranchDbPopulated(currentRegion, background = false)
            if (regionCount(currentRegion) == 0) {
                _fetchState.update { it.copy(isLoading = false, isOffline = true, statusMessage = null, downloadProgress = null) }
                return emptyMap()
            }
        } else if (isRegionStale(currentRegion)) {
            queueRefresh(currentRegion)
        }
        prefs.edit().putString(PREF_LAST_REGION, currentRegion.name).apply()
        return withContext(Dispatchers.Default) {
            calculateNearestFromLocalDb(userLat, userLon, currentRegion)
        }
    }

    private fun isRegionStale(region: Region): Boolean {
        val downloadedAt = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(prefKeyForRegion(region), 0L)
        return System.currentTimeMillis() - downloadedAt > BRANCH_DB_TTL_MS
    }

    // ── Local DB calculation ─────────────────────────────────────────────────

    private suspend fun calculateNearestFromLocalDb(
        userLat: Double,
        userLon: Double,
        region: Region,
        publish: Boolean = true
    ): Map<String, Pair<Double, Double>> {
        val enabledNames = withContext(Dispatchers.IO) { dao.getEnabledBusinessNames().toSet() }
        val enabledBuiltInBrands = BRAND_TAGS.filterKeys { it in enabledNames }
        val customBrands = withContext(Dispatchers.IO) {
            dao.getCustomOsmBrandMappings().associate { it.businessName to it.osmBrandTag!! }
        }
        val allBrands = enabledBuiltInBrands + customBrands
        val enabledBrandTags = allBrands.values.toSet()

        val (south, west, north, east) = region.bounds()
        val allBranches = withContext(Dispatchers.IO) { branchLocationDao.getByBbox(south, north, west, east) }

        val nearest     = mutableMapOf<String, Pair<Double, Double>>()
        val nearestDist = mutableMapOf<String, Double>()

        for (branch in allBranches) {
            // Normalise curly apostrophe at read-time for rows stored before the parse-time fix.
            val brandTag = branch.brandTag.replace('\u2019', '\'')
            if (brandTag !in enabledBrandTags) continue
            val dist = haversineMeters(userLat, userLon, branch.lat, branch.lon)
            if (dist < (nearestDist[brandTag] ?: Double.MAX_VALUE)) {
                nearest[brandTag]     = branch.lat to branch.lon
                nearestDist[brandTag] = dist
            }
        }

        val result = allBrands.mapNotNull { (businessName, brandTag) ->
            nearest[brandTag]?.let { coords -> businessName to coords }
        }.toMap()

        Log.d(TAG, "Nearest branches: ${result.size} brands from ${allBranches.size} locations in DB")
        if (publish) _fetchState.value = BranchFetch(
            branches = result,
            isLoading = false,
            isOffline = !isNetworkAvailable()
        )
        return result
    }

    // ── Branch DB population ─────────────────────────────────────────────────

    private suspend fun ensureBranchDbPopulated(region: Region, background: Boolean) {
        if (!isNetworkAvailable()) {
            val count = regionCount(region)
            if (count == 0) {
                Log.w(TAG, "Branch DB empty and no network — cannot download")
                recordDiagnostic("${region.name}: no cached data and no network access")
                _fetchState.value = BranchFetch(isLoading = false, isOffline = true)
            } else {
                Log.w(TAG, "Branch DB stale but no network — using existing $count locations")
            }
            return
        }

        val nowMs = System.currentTimeMillis()
        // Respect server cooldown for all callers. The UI displays the remaining delay
        // rather than repeatedly switching to a loading screen.
        if (nowMs < overpassBackoffUntilMs) {
            Log.w(TAG, "Overpass backoff active — skipping background download")
            return
        }

        downloadMutex.withLock {
            // Re-check after acquiring lock — bail if fresh data appeared while we were waiting,
            // or if the backoff was set by the coroutine that held the mutex before us.
            if (!isRegionStale(region) && regionCount(region) > 0) {
                return@withLock
            }
            if (System.currentTimeMillis() < overpassBackoffUntilMs) {
                Log.w(TAG, "Overpass backoff active (set while waiting for mutex) — skipping background download")
                return@withLock
            }

            Log.i(TAG, if (background) "Background: Downloading ${region.displayName}" else "Downloading ${region.displayName}")
            recordDiagnostic("${region.name}: NETWORK DOWNLOAD START (${if (background) "background update" else "initial download"})")
            if (!background) _fetchState.update { it.copy(isLoading = true, statusMessage = "Downloading ${region.displayName} locations…") }

            try {
                val downloaded = downloadAllBranchesForRegion(region) { current, total ->
                    if (!background) {
                        _fetchState.update { it.copy(
                            downloadProgress = current to total,
                            statusMessage = "Downloading ${region.displayName} locations…"
                        )}
                    }
                }

                // If Overpass returned HTTP 200 but zero locations (runtime error, empty bbox, etc.)
                // treat it as a failure so we retry next time rather than caching a broken TTL.
                if (downloaded.isEmpty()) {
                    overpassBackoffUntilMs = System.currentTimeMillis() + OVERPASS_BACKOFF_MS
                    Log.e(TAG, "${region.displayName} download returned 0 locations — not saving TTL")
                    recordDiagnostic("${region.name}: network download returned no locations; existing cache retained")
                    if (!background) {
                        _fetchState.update { it.copy(isLoading = false, statusMessage = null, downloadProgress = null, isOffline = true) }
                    }
                    return@withLock
                }

                if (!background) _fetchState.update { it.copy(
                    downloadProgress = null,
                    statusMessage = "Saving ${downloaded.size} locations to your device…"
                )}
                withContext(Dispatchers.IO) {
                    // Only delete branches from this region's bbox area before inserting fresh data.
                    // This preserves the other region's data if already downloaded.
                    // bbox format: "minLat,minLon,maxLat,maxLon" (Overpass south,west,north,east)
                    val (bboxMinLat, bboxMinLon, bboxMaxLat, bboxMaxLon) =
                        region.bbox.split(",").map { it.trim().toDouble() }
                    branchLocationDao.replaceRegion(bboxMinLat, bboxMaxLat, bboxMinLon, bboxMaxLon, downloaded)
                }
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putLong(prefKeyForRegion(region), System.currentTimeMillis()).apply()
                Log.i(TAG, "Branch DB updated for ${region.displayName}: ${downloaded.size} locations")
                recordSource(region, "OpenStreetMap network download")
                recordDiagnostic("${region.name}: NETWORK DOWNLOAD SUCCESS — ${downloaded.size} locations saved")
                if (!background) _fetchState.update { it.copy(statusMessage = null, downloadProgress = null) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Do not swallow coroutine cancellation — let it propagate so OkHttp calls
                // are properly cancelled via invokeOnCompletion and connections are released.
                Log.w(TAG, "${region.displayName} download cancelled")
                if (!background) _fetchState.update { it.copy(isLoading = false, statusMessage = null, downloadProgress = null) }
                throw e
            } catch (e: Exception) {
                overpassBackoffUntilMs = System.currentTimeMillis() + OVERPASS_BACKOFF_MS
                Log.e(TAG, "${region.displayName} branch download failed: ${e.message}")
                recordDiagnostic("${region.name}: network download failed (${e.javaClass.simpleName}); existing cache retained")
                if (!background) {
                    val dbStillEmpty = regionCount(region) == 0
                    _fetchState.update { it.copy(isLoading = false, statusMessage = null, downloadProgress = null, isOffline = dbStillEmpty) }
                }
            }
        }
    }

    /**
     * Downloads brands in chunks of [DOWNLOAD_GROUP_SIZE], calling [onProgress] after each group
     * completes with (completedGroups, totalGroups). Throws on unrecoverable failure.
     */
    private suspend fun downloadAllBranchesForRegion(
        region: Region,
        onProgress: ((current: Int, total: Int) -> Unit)? = null
    ): List<BranchLocation> {
        val customBrands = withContext(Dispatchers.IO) {
            dao.getCustomOsmBrandMappings().map { it.osmBrandTag!! }
        }
        val allBrandTags = (brandsForRegion(region).values + customBrands).distinct()
        val groups = allBrandTags.chunked(DOWNLOAD_GROUP_SIZE)
        val total = groups.size
        val allLocations = mutableListOf<BranchLocation>()

        // Emit (0, total) immediately so the UI switches from indeterminate to determinate right away
        onProgress?.invoke(0, total)

        for ((index, group) in groups.withIndex()) {
            val groupNum = index + 1
            Log.i(TAG, "Downloading group $groupNum/$total for ${region.displayName} (${group.size} brands)")
            val locations = downloadBrandGroup(group, region)
            allLocations.addAll(locations)
            onProgress?.invoke(groupNum, total)
            if (groupNum < total) kotlinx.coroutines.delay(1_000L)
        }
        return allLocations
    }

    /** Runs a single Overpass query for a subset of brand tags within [region]. */
    private suspend fun downloadBrandGroup(brandTags: List<String>, region: Region): List<BranchLocation> {
        val brandsQuery = brandTags.joinToString("\n") { brand ->
            val escaped = brand.replace("\"", "\\\"")
            """  nwr["brand"="$escaped"](${region.bbox});"""
        }
        val query = "[out:json][timeout:120][maxsize:52428800];\n(\n$brandsQuery\n);\nout center;"
        val body = "data=${Uri.encode(query)}".toRequestBody("application/x-www-form-urlencoded".toMediaType())

        var lastException: Exception? = null
        for (url in OVERPASS_ENDPOINTS) {
            val request = Request.Builder().url(url).post(body)
                .header("User-Agent", "Appdar-Android/1.0 (nearby business widget; low-frequency cached queries)")
                .build()
            try {
                val call = bulkClient.newCall(request)
                currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
                val (code, json) = withContext(Dispatchers.IO) {
                    call.execute().use { response ->
                        response.code to (response.body?.string() ?: "")
                    }
                }
                if (code !in 200..299) {
                    Log.w(TAG, "Group download: $url returned HTTP $code — trying next mirror")
                    lastException = IOException("Overpass HTTP $code")
                    continue
                }
                if (json.isEmpty()) throw IllegalStateException("Empty response body")
                if (url != OVERPASS_ENDPOINTS.first()) Log.i(TAG, "Group succeeded via mirror: $url")
                // Log first 300 chars so we can see Overpass errors (runtime errors, empty results) in logcat
                Log.d(TAG, "Overpass response preview: ${json.take(300).replace('\n', ' ')}")
                return parseBranchLocations(json)
            } catch (e: IOException) {
                lastException = e
                Log.w(TAG, "Group download failed at $url — trying next mirror")
            }
        }
        overpassBackoffUntilMs = System.currentTimeMillis() + OVERPASS_BACKOFF_MS
        Log.w(TAG, "All mirrors failed for group — backing off ${OVERPASS_BACKOFF_MS / 60000} min")
        throw lastException ?: IOException("All Overpass mirrors failed")
    }

    private fun parseBranchLocations(json: String): List<BranchLocation> {
        val response = JSONObject(json)
        if (response.has("remark")) throw IOException("Incomplete Overpass response: ${response.optString("remark")}")
        val elements = response.getJSONArray("elements")
        val result = mutableListOf<BranchLocation>()
        for (i in 0 until elements.length()) {
            val el    = elements.getJSONObject(i)
            val tags  = el.optJSONObject("tags") ?: continue
            // Normalise curly/smart apostrophe (U+2019) → straight apostrophe (U+0027) so OSM
            // tags like "Domino\u2019s" match the straight-quote strings in BRAND_TAGS.
            val brand = tags.optString("brand")
                .takeIf { it.isNotEmpty() }
                ?.replace('\u2019', '\'')
                ?: continue
            val (lat, lon) = when (el.getString("type")) {
                "node" -> el.getDouble("lat") to el.getDouble("lon")
                else   -> {
                    val center = el.optJSONObject("center") ?: continue
                    center.getDouble("lat") to center.getDouble("lon")
                }
            }
            result.add(BranchLocation(brandTag = brand, lat = lat, lon = lon))
        }
        Log.d(TAG, "Parsed ${result.size} branch locations from Overpass response")
        return result
    }

    // ── Single-brand download (new custom place) ─────────────────────────────

    /**
     * Downloads all branches for a single [brandTag] within the user's current region bbox
     * and appends them to the local DB. Called immediately after a new custom place passes
     * OSM validation so the new brand appears instantly without waiting for the 30-day refresh.
     */
    fun downloadBrandAndStore(brandTag: String, userLat: Double? = null, userLon: Double? = null) {
        val region = if (userLat != null && userLon != null) detectRegion(userLat, userLon) else Region.UK
        backgroundScope.launch {
            if (!isNetworkAvailable()) {
                Log.w(TAG, "No network — cannot download branches for '$brandTag'")
                return@launch
            }
            Log.i(TAG, "Downloading ${region.displayName} branches for new brand: '$brandTag'")
            try {
                val escaped = brandTag.replace("\"", "\\\"")
                val query = "[out:json][timeout:60][maxsize:10485760];\n" +
                    "(\n  nwr[\"brand\"=\"$escaped\"](${region.bbox});\n);\nout center;"
                val body = "data=${Uri.encode(query)}".toRequestBody("application/x-www-form-urlencoded".toMediaType())

                var responseJson: String? = null
                for (url in OVERPASS_ENDPOINTS) {
                    val request = Request.Builder().url(url).post(body)
                        .header("User-Agent", "Appdar-Android/1.0 (nearby business widget; low-frequency cached queries)")
                        .build()
                    try {
                        val json = withContext(Dispatchers.IO) {
                            quickClient.newCall(request).execute().use { resp ->
                                if (!resp.isSuccessful) { Log.w(TAG, "Brand download $url returned ${resp.code}"); null }
                                else resp.body?.string()
                            }
                        }
                        if (json != null) { responseJson = json; break }
                    } catch (e: IOException) {
                        Log.w(TAG, "Brand download failed at $url: ${e.message}")
                    }
                }
                val json = responseJson ?: run { Log.e(TAG, "All mirrors failed for '$brandTag'"); return@launch }
                val branches = parseBranchLocations(json)
                if (branches.isNotEmpty()) {
                    withContext(Dispatchers.IO) { branchLocationDao.insertAll(branches) }
                    Log.i(TAG, "Stored ${branches.size} ${region.displayName} branches for '$brandTag'")
                } else {
                    Log.w(TAG, "No ${region.displayName} branches found for '$brandTag'")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Brand download failed for '$brandTag'", e)
            }
        }
    }

    // ── Brand validation ─────────────────────────────────────────────────────

    suspend fun validateAndResolveBrandName(
        businessName: String,
        userLat: Double? = null,
        userLon: Double? = null
    ): String? {
        val trimmed = businessName.trim()
        BRAND_TAGS[trimmed]?.let { return it }
        BRAND_TAGS.entries.firstOrNull { it.key.equals(trimmed, ignoreCase = true) }?.value?.let { return it }

        return withContext(Dispatchers.IO) {
            try {
                val escaped = trimmed.replace("\"", "\\\"")
                val areaFilter = if (userLat != null && userLon != null)
                    "(around:100000,$userLat,$userLon)" else ""
                val query = """[out:json][timeout:30];nwr["brand"~"^${escaped}${"$"}","i"]$areaFilter;out ids 1;"""
                val body = "data=${Uri.encode(query)}".toRequestBody("application/x-www-form-urlencoded".toMediaType())
                val request = Request.Builder().url(OVERPASS_ENDPOINTS.first()).post(body)
                    .header("User-Agent", "Appdar-Android/1.0 (nearby business widget; low-frequency cached queries)")
                    .build()
                val responseJson = quickClient.newCall(request).execute().use { it.body?.string() }
                    ?: return@withContext null
                val elements = JSONObject(responseJson).optJSONArray("elements")
                if (elements != null && elements.length() > 0) {
                    Log.d(TAG, "OSM brand validated: '$trimmed' — ${elements.length()} location(s)")
                    trimmed
                } else {
                    Log.d(TAG, "OSM brand not found: '$trimmed'")
                    null
                }
            } catch (e: Exception) {
                Log.e(TAG, "OSM brand validation failed for '$trimmed'", e)
                null
            }
        }
    }
    // ── Haversine ────────────────────────────────────────────────────────────

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }
}
