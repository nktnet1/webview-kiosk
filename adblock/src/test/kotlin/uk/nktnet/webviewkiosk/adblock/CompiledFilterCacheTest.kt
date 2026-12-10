package uk.nktnet.webviewkiosk.adblock

import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uk.nktnet.webviewkiosk.adblock.engine.CacheStringWriter
import uk.nktnet.webviewkiosk.adblock.engine.CompiledFilterCache
import uk.nktnet.webviewkiosk.adblock.engine.CompiledRuleSet
import uk.nktnet.webviewkiosk.adblock.engine.CosmeticRule
import uk.nktnet.webviewkiosk.adblock.engine.DomainScope
import uk.nktnet.webviewkiosk.adblock.engine.FilterCompiler

class CompiledFilterCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun warmCacheReportsIndexPreparationPhases() {
        val file = File(folder.root, "index-timings.bin")
        val lists =
            listOf(
                $$"||ads.example^$script,domain=site.example\n" +
                    "site.example##.advert\n" +
                    "site.example##+js(json-prune-fetch-response, ads)",
            )
        KotlinFilterEngine(file).replace(lists)
        val restored = KotlinFilterEngine(file)
        val stages = mutableListOf<RuleLoadStage>()
        restored.replace(lists, stages::add)

        assertTrue(RuleLoadStage.RESTORING in stages)
        assertFalse(RuleLoadStage.SAVING_CACHE in stages)
        val timings = requireNotNull(restored.lastIndexTimings)
        for (phase in
            listOf(
                "SCRIPTLET_ROUTING",
                "SCRIPTLET_INJECTION",
                "COSMETIC_ROUTING",
                "NETWORK_PARTITION",
                "NETWORK_ROUTING",
                "OTHER",
            )) {
            assertTrue(
                "Missing $phase from $timings",
                Regex("$phase=\\d+ms").containsMatchIn(timings),
            )
        }
        val restoreTimings = requireNotNull(restored.lastRestoreTimings)
        for (phase in
            listOf(
                "NETWORK_RULES",
                "COSMETIC_RULES",
                "SCRIPTLET_RULES",
                "NETWORK_BUCKETS",
                "PAGE_BUCKETS",
                "FOOTER",
            )) {
            assertTrue(
                "Missing $phase from $restoreTimings",
                Regex("$phase=\\d+ms").containsMatchIn(restoreTimings),
            )
        }
        assertTrue("Missing record count", "records=" in restoreTimings)
        assertTrue("Missing string count", "strings=" in restoreTimings)
        assertTrue("Missing cache byte count", "bytes=" in restoreTimings)
        restored.clear()
        assertNull(restored.lastIndexTimings)
        assertNull(restored.lastRestoreTimings)
    }

    @Test
    fun cachedEngineMatchesTheEntireNetworkFixtureCorpusWithoutReparsing() {
        val file = File(folder.root, "compiled.bin")
        javaClass
            .getResourceAsStream("/adblock/network.tsv")!!
            .bufferedReader()
            .useLines { lines ->
                for (line in lines.drop(1)) {
                    val fields = line.split('\t')
                    val lists = listOf(fields[1].replace("\\n", "\n"))
                    KotlinFilterEngine(file).replace(lists)
                    val stages = mutableListOf<RuleLoadStage>()
                    val restored = KotlinFilterEngine(file)
                    restored.replace(lists, stages::add)
                    assertFalse(fields[0], RuleLoadStage.COMPILING in stages)
                    assertTrue(fields[0], RuleLoadStage.RESTORING in stages)
                    assertEquals(
                        fields[0],
                        fields[6] == "1",
                        restored.shouldBlock(
                            fields[2],
                            fields[3],
                            fields[4],
                            fields[5],
                        ),
                    )
                }
            }
    }

    @Test
    fun cachePreservesNormalizedConditionsCosmeticsAndCrossListBadfilter() {
        val lists =
            listOf(
                "||ads.example^\n@@||ads.example/allowed\n" +
                    $$"||tracker.example^$script,third-party," +
                    "domain=site.example|~safe.site.example,method=GET|~POST\n" +
                    $$"||important.example^$important,match-case\n@@||page.example^$generichide\n" +
                    "##.ad\nsite.example,~safe.site.example##.sponsor\nsite.example#@#.ad\n" +
                    $$"||unsupported.example^$redirect=noop\n" +
                    "0.0.0.0 hosts.example\n||例子.测试^",
                $$"||ads.example^$badfilter\n##.ad",
            )
        val file = File(folder.root, "compiled.bin")
        val cache = CompiledFilterCache(file)
        val original = FilterCompiler.parse(lists)
        cache.write(cache.key(lists), original)
        val restored = cache.read(cache.key(lists))!!
        assertEquals(original.networks.toList(), restored.networks.toList())
        assertEquals(original.cosmetics.toList(), restored.cosmetics.toList())
        assertEquals(original.skippedRules, restored.skippedRules)
        val engine = KotlinFilterEngine(file).also { it.replace(lists) }
        assertFalse(
            engine.shouldBlock(
                "https://ads.example/pixel",
                "https://site.example/",
                "other",
                "GET",
            ),
        )
        assertTrue(
            engine.shouldBlock(
                "https://hosts.example/pixel",
                "https://site.example/",
                "other",
                "GET",
            ),
        )
        assertTrue(
            engine.shouldBlock(
                "https://tracker.example/a",
                "https://site.example/",
                "script",
                "GET",
            ),
        )
        assertFalse(
            engine.shouldBlock(
                "https://tracker.example/a",
                "https://safe.site.example/",
                "script",
                "GET",
            ),
        )
        assertFalse(
            engine.shouldBlock(
                "https://tracker.example/a",
                "https://site.example/",
                "script",
                "POST",
            ),
        )
        assertEquals(
            listOf(".sponsor"),
            engine.cosmeticSelectors(
                "https://site.example/",
                listOf("ad"),
                emptyList(),
            ),
        )
        assertEquals(
            emptyList<String>(),
            engine.cosmeticSelectors(
                "https://page.example/",
                listOf("ad"),
                emptyList(),
            ),
        )
        assertEquals(1, engine.unsupportedRuleCount())
    }

    @Test
    fun cachePreservesEntityDestinationsProceduresAndSurrogates() {
        val lists =
            listOf(
                $$"||ads.example^$script,redirect=noopjs,to=ads.example\n" +
                    $$"*$image,from=publisher.*,denyallow=trusted.example\n" +
                    "publisher.*##.ad:has-text(Sponsored)\n" +
                    "publisher.*#@#.ad:has-text(Sponsored)\n" +
                    "publisher.*##.banner:remove()",
            )
        val file = File(folder.root, "advanced.bin")
        val cache = CompiledFilterCache(file)
        val original = FilterCompiler.parse(lists)
        cache.write(cache.key(lists), original)
        val restored = cache.read(cache.key(lists))!!
        assertEquals(original.networks.toList(), restored.networks.toList())
        assertEquals(original.cosmetics.toList(), restored.cosmetics.toList())
        val engine = KotlinFilterEngine(file)
        val stages = mutableListOf<RuleLoadStage>()
        engine.replace(lists, stages::add)
        assertTrue(RuleLoadStage.RESTORING in stages)
        assertEquals(
            BlockingResponse.EMPTY_SCRIPT,
            engine.responseFor(
                "https://ads.example/a.js",
                "https://publisher.co.uk/",
                "script",
                "GET",
            ),
        )
        assertEquals(
            BlockingResponse.ALLOW,
            engine.responseFor(
                "https://other.example/a.js",
                "https://unrelated.example/",
                "script",
                "GET",
            ),
        )
        assertEquals(
            1,
            engine.cosmeticProcedures("https://www.publisher.co.uk/").size,
        )
    }

    @Test
    fun cacheRestoresStyleAttributeRemovalAndRedirectOnlyRules() {
        val lists =
            listOf(
                $$"||ads.example^$script\n" +
                    $$"*$script,redirect-rule=noopjs,domain=site.example\n" +
                    "site.example##.ad:style(height: 1px !important)\n" +
                    "site.example##a:remove-attr(href)\n" +
                    "site.example##.sponsor:upward(.container > div)",
            )
        val file = File(folder.root, "rules.bin")
        val original = KotlinFilterEngine(file).also { it.replace(lists) }
        val restored = KotlinFilterEngine(file)
        val stages = mutableListOf<RuleLoadStage>()
        restored.replace(lists, stages::add)
        assertTrue(RuleLoadStage.RESTORING in stages)
        assertFalse(RuleLoadStage.COMPILING in stages)
        assertEquals(
            original.cosmeticProcedures("https://site.example/"),
            restored.cosmeticProcedures("https://site.example/"),
        )
        assertEquals(
            BlockingResponse.EMPTY_SCRIPT,
            restored.responseFor(
                "https://ads.example/a.js",
                "https://site.example/",
                "script",
                "GET",
            ),
        )
        assertEquals(
            BlockingResponse.ALLOW,
            restored.responseFor(
                "https://other.example/a.js",
                "https://site.example/",
                "script",
                "GET",
            ),
        )
    }

    @Test
    fun exactContentAndListBoundariesInvalidateTheCache() {
        val file = File(folder.root, "compiled.bin")
        val cache = CompiledFilterCache(file)
        assertFalse(
            cache.key(listOf("ab", "c")).contentEquals(cache.key(listOf("a", "bc"))),
        )
        val engine = KotlinFilterEngine(file)
        engine.replace(listOf("||old.example^", "@@||old.example^"))
        val stages = mutableListOf<RuleLoadStage>()
        engine.replace(listOf("||new.example^"), stages::add)
        assertTrue(RuleLoadStage.COMPILING in stages)
        assertTrue(
            engine.shouldBlock(
                "https://new.example/a",
                "https://site.example/",
                "other",
                "GET",
            ),
        )
        assertFalse(
            engine.shouldBlock(
                "https://old.example/a",
                "https://site.example/",
                "other",
                "GET",
            ),
        )
        // Dropping a disabled exception list must also invalidate the previous
        // snapshot.
        engine.replace(listOf("||old.example^"))
        assertTrue(
            engine.shouldBlock(
                "https://old.example/a",
                "https://site.example/",
                "other",
                "GET",
            ),
        )
    }

    @Test
    fun missingTruncatedCorruptAndIncompatibleCachesRecompileAndRepair() {
        val file = File(folder.root, "compiled.bin")
        val cache = CompiledFilterCache(file, compatibilityVersion = 1)
        val lists = listOf("||ads.example^\n##.ad")
        KotlinFilterEngine(file, cacheVersion = 1).replace(lists)
        val valid = file.readBytes()
        val variants =
            listOf(
                byteArrayOf(),
                valid.copyOf(valid.size / 2),
                valid.copyOf().apply { this[4] = 127 }, // Unknown cache format.
                valid.copyOf().apply {
                    this[8] = 127
                }, // Different explicit engine cache salt.
                valid.copyOf().apply {
                    this[lastIndex - 10] =
                        (this[lastIndex - 10].toInt() xor 1).toByte()
                },
                valid + byteArrayOf(1),
            )
        for (bytes in variants) {
            file.writeBytes(bytes)
            val stages = mutableListOf<RuleLoadStage>()
            val engine = KotlinFilterEngine(file, cacheVersion = 1)
            engine.replace(lists, stages::add)
            assertTrue(RuleLoadStage.RESTORING in stages)
            assertTrue(
                engine.shouldBlock(
                    "https://ads.example/a",
                    "https://site.example/",
                    "other",
                    "GET",
                ),
            )
            assertNotNull(cache.read(cache.key(lists)))
        }
        file.delete()
        val stages = mutableListOf<RuleLoadStage>()
        KotlinFilterEngine(file, cacheVersion = 1).replace(lists, stages::add)
        assertTrue(RuleLoadStage.RESTORING in stages)
    }

    @Test
    fun compactScopesRoundTripEveryDomainAndEntityCombination() {
        val file = File(folder.root, "scope-masks.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(listOf("scope-mask-test"))
        val original =
            (0..15).map { mask ->
                fun field(bit: Int, value: String): Set<String> =
                    if (mask and bit != 0) {
                        setOf(value)
                    } else {
                        emptySet()
                    }
                CosmeticRule(
                    ".selector$mask",
                    DomainScope(
                        included = field(1, "site.example"),
                        excluded = field(2, "not.site.example"),
                        includedEntities = field(4, "publisher"),
                        excludedEntities = field(8, "blocked"),
                    ),
                    exception = false,
                )
            }
        cache.write(key, CompiledRuleSet(emptyList(), original, 0))
        val restored = requireNotNull(cache.read(key))
        assertEquals(original, restored.cosmetics.toList())
        assertTrue(restored.cosmetics.first().domains === DomainScope.ANY)
    }

    @Test
    fun cacheRoundTripsMoreUniqueCosmeticSelectorsThanTheInterningLimit() {
        val file = File(folder.root, "many-selectors.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(listOf("many-selectors"))
        val cosmetics =
            (0..17_000).map { index ->
                CosmeticRule(".unique-$index", DomainScope.ANY, exception = false)
            } +
                CosmeticRule(".unique-0", DomainScope.ANY, exception = false) +
                CosmeticRule(".unique-17000", DomainScope.ANY, exception = false)
        cache.write(key, CompiledRuleSet(emptyList(), cosmetics, skippedRules = 0))

        val timings = mutableListOf<String>()
        val restored = requireNotNull(cache.read(key, onTimings = timings::add))
        assertEquals(cosmetics, restored.cosmetics.toList())
        assertTrue("strings=16384" in timings.single())
    }

    @Test
    fun cacheKeepsRecurringScopesCompactAfterTheDictionaryFills() {
        val file = File(folder.root, "recurring-scopes.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(listOf("recurring-scopes"))
        val scope =
            DomainScope(
                included =
                    (1..4)
                        .map {
                            "publisher$it.${"x".repeat(55)}.${"y".repeat(55)}.example"
                        }
                        .toSet(),
            )
        val unique =
            (0..17_000).map { CosmeticRule(".unique-$it", DomainScope.ANY, false) }
        val recurring = (0..2_000).map { CosmeticRule(".scoped-$it", scope, false) }
        val cosmetics = unique + recurring

        cache.write(key, CompiledRuleSet(emptyList(), cosmetics, skippedRules = 0))

        assertEquals(cosmetics, requireNotNull(cache.read(key)).cosmetics.toList())
        assertTrue(
            "The recurring domains should share dictionary entries",
            file.length() < 1_000_000,
        )
    }

    @Test
    fun maximumLengthCacheStringsRoundTripWithoutTruncation() {
        val file = File(folder.root, "maximum-length-selectors.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(listOf("maximum-length-selectors"))
        val cosmetics =
            listOf(
                CosmeticRule(
                    "." + "a".repeat(CacheStringWriter.MAX_LENGTH - 1),
                    DomainScope.ANY,
                    exception = false,
                ),
                CosmeticRule(
                    "." + "\u4e16".repeat(CacheStringWriter.MAX_LENGTH - 1),
                    DomainScope.ANY,
                    exception = false,
                ),
            )

        cache.write(key, CompiledRuleSet(emptyList(), cosmetics, skippedRules = 0))
        assertEquals(cosmetics, requireNotNull(cache.read(key)).cosmetics.toList())
    }

    @Test
    fun oversizedCacheStringsAreNotPersisted() {
        val file = File(folder.root, "oversized-selector.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(listOf("oversized-selector"))
        val cosmetics =
            listOf(
                CosmeticRule(
                    "." + "x".repeat(CacheStringWriter.MAX_LENGTH),
                    DomainScope.ANY,
                    exception = false,
                ),
            )

        // Cache serialization is optional and must not reject the compiled rules.
        cache.write(key, CompiledRuleSet(emptyList(), cosmetics, skippedRules = 0))
        assertNull(cache.read(key))
        assertFalse(file.exists())

        // A failed replacement must also leave a previously valid cache intact.
        val valid =
            CompiledRuleSet(
                emptyList(),
                listOf(CosmeticRule(".valid", DomainScope.ANY, exception = false)),
                skippedRules = 0,
            )
        cache.write(key, valid)
        val saved = file.readBytes()
        cache.write(key, CompiledRuleSet(emptyList(), cosmetics, skippedRules = 0))
        assertArrayEquals(saved, file.readBytes())
        assertEquals(
            valid.cosmetics.toList(),
            requireNotNull(cache.read(key)).cosmetics.toList(),
        )
    }

    @Test
    fun invalidScopeMaskWithCorrectChecksumIsRejected() {
        val file = File(folder.root, "scope-invalid.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(listOf("||ads.example^"))
        cache.write(key, FilterCompiler.parse(listOf("||ads.example^")))
        val bytes = file.readBytes()
        val input = ByteBuffer.wrap(bytes)
        input.position(3 * Int.SIZE_BYTES + 32 + 3 * Int.SIZE_BYTES)
        assertEquals(0, input.get().toInt()) // Enabled network record.
        var nextStringId = 0
        fun skipString() {
            val id = input.int
            if (id == nextStringId) {
                nextStringId++
                val tag = input.short.toInt() and 0xffff
                val count = tag and 0x7fff
                input.position(
                    input.position() +
                        count *
                            if (tag and 0x8000 != 0) {
                                2
                            } else {
                                1
                            },
                )
            }
        }
        skipString() // Pattern text.
        input.get() // Pattern flags.
        skipString() // Indexed hostname.
        val scopeOffset = input.position()
        assertEquals(0, bytes[scopeOffset].toInt()) // Unrestricted source scope.
        bytes[scopeOffset] = 0x80.toByte()
        repairChecksum(bytes)
        file.writeBytes(bytes)
        assertNull(cache.read(key))
    }

    @Test
    fun checksumRemainsValidAcrossReadBufferBoundariesAndExcludesTrailer() {
        val lists =
            listOf((0 until 12_000).joinToString("\n") { "||ads$it.example.org^" })
        val file = File(folder.root, "buffered.bin")
        val cache = CompiledFilterCache(file)
        val key = cache.key(lists)
        val rules = FilterCompiler.parse(lists)
        val indexed = rules.build()
        cache.write(key, rules, indexed.networkIndexes, indexed.pageIndexes)
        assertTrue(file.length() > 64 * 1024)
        val restoreTimings = mutableListOf<String>()
        val validated =
            requireNotNull(cache.read(key, onTimings = restoreTimings::add))
        assertTrue(validated.build().restoredNetworkIndexes)
        assertEquals(1, restoreTimings.size)

        val intact = file.readBytes()
        file.writeBytes(
            intact.copyOf().apply {
                this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
            },
        )
        assertNull(cache.read(key, onTimings = restoreTimings::add))

        file.writeBytes(intact + byteArrayOf(1))
        assertNull(cache.read(key, onTimings = restoreTimings::add))
        assertEquals(1, restoreTimings.size)
    }

    @Test
    fun previousSchemaRecompilesAggregateAndSourceShardsOnlyOnce() {
        val file = File(folder.root, "schema.bin")
        val lists =
            listOf(
                "||ads.example^\nsite.example##.advert",
                "site.example##+js(set, marker, false)",
            )
        val original = KotlinFilterEngine(file)
        original.replace(lists)
        val current = ByteBuffer.wrap(file.readBytes()).getInt(4)
        assertTrue(current > 19)
        val shards = File(folder.root, "${file.name}.sources")
        val files = shards.listFiles()!!.filter { it.extension == "bin" } + file
        assertEquals(3, files.size)
        for (snapshot in files) {
            val bytes = snapshot.readBytes()
            // The schema is rejected before records are read, regardless of their
            // layout. Repair CRC32 so a checksum failure cannot mask that check.
            ByteBuffer.wrap(bytes).putInt(4, 19)
            repairChecksum(bytes)
            snapshot.writeBytes(bytes)
        }
        val stages = mutableListOf<RuleLoadStage>()
        val rebuilt = KotlinFilterEngine(file)
        rebuilt.replace(lists, stages::add)
        assertTrue(RuleLoadStage.COMPILING in stages)
        assertTrue(RuleLoadStage.SAVING_CACHE in stages)
        for (snapshot in files) {
            assertEquals(current, ByteBuffer.wrap(snapshot.readBytes()).getInt(4))
        }
        stages.clear()
        val warm = KotlinFilterEngine(file)
        warm.replace(lists, stages::add)
        assertTrue(RuleLoadStage.RESTORING in stages)
        assertFalse(RuleLoadStage.COMPILING in stages)
        assertFalse(RuleLoadStage.SAVING_CACHE in stages)
        assertTrue(
            warm.shouldBlock(
                "https://ads.example/pixel",
                "https://site.example/",
                "image",
                "GET",
            ),
        )
        assertEquals(
            original.cosmeticSelectors(
                "https://site.example/",
                emptyList(),
                emptyList(),
            ),
            warm.cosmeticSelectors(
                "https://site.example/",
                emptyList(),
                emptyList(),
            ),
        )
        assertEquals(original.scriptletInjection(), warm.scriptletInjection())
    }

    @Test
    fun checksumCorrectInvalidStringReferencesAndLengthsAreRejected() {
        val file = File(folder.root, "invalid-string.bin")
        val cache = CompiledFilterCache(file)
        val lists = listOf("||ads.example^")
        val key = cache.key(lists)
        cache.write(key, FilterCompiler.parse(lists))
        val valid = file.readBytes()
        // Header: magic/schema/salt/key + total/skipped/network counts, then the
        // first network's disabled byte, string ID and tagged string length.
        val stringId = 3 * Int.SIZE_BYTES + 32 + 3 * Int.SIZE_BYTES + 1
        for (reference in listOf(-2, 1, Int.MAX_VALUE)) {
            val bytes = valid.copyOf()
            ByteBuffer.wrap(bytes).putInt(stringId, reference)
            repairChecksum(bytes)
            file.writeBytes(bytes)
            assertNull(cache.read(key))
        }
        val tooLong = CacheStringWriter.MAX_LENGTH + 1
        for (tag in listOf(tooLong, 0x8000 or tooLong, 0xffff)) {
            val bytes = valid.copyOf()
            ByteBuffer.wrap(bytes).putShort(stringId + Int.SIZE_BYTES, tag.toShort())
            repairChecksum(bytes)
            file.writeBytes(bytes)
            assertNull(cache.read(key))
        }
    }

    private fun repairChecksum(bytes: ByteArray) {
        val size = bytes.size - Long.SIZE_BYTES
        val checksum = CRC32().apply { update(bytes, 0, size) }.value
        ByteBuffer.wrap(bytes).putLong(size, checksum)
    }

    @Test
    fun unavailableCacheStorageDoesNotPreventBlocking() {
        val parent = folder.newFile("not-a-directory")
        val engine = KotlinFilterEngine(File(parent, "compiled.bin"))
        engine.replace(listOf("||ads.example^"))
        assertTrue(
            engine.shouldBlock(
                "https://ads.example/a",
                "https://site.example/",
                "other",
                "GET",
            ),
        )
    }
}
