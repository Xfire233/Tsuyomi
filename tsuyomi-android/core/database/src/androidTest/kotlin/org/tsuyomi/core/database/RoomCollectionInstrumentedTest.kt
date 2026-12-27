/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.core.database.room.ReadingProgressEntity
import org.tsuyomi.core.database.room.UnresolvedUpdateEntity
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.shared.librarydomain.LocalPublicationMetadata
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.smartshelf.MatchMode
import org.tsuyomi.shared.smartshelf.ProgressState
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode

@RunWith(AndroidJUnit4::class)
class RoomCollectionInstrumentedTest {
    private val fixture = RoomLibraryRepositoryInstrumentedTestFixture()
    private val database get() = fixture.database
    private val repository get() = fixture.repository

    @After
    fun closeDatabase() = fixture.close()
    @Test
    fun local_publications_participate_in_generic_smart_rules_but_never_remote_source_rules() = runBlocking {
        val local = BookIdentity.Local("f2b8ef64-9375-4fc1-b7c9-274b4beafed1")
        repository.addToLibrary(LibraryBook(local, "Local", Instant.EPOCH, Instant.EPOCH,
            localPublication = LocalPublicationMetadata(LocalPublicationFormat.EPUB, "a".repeat(64), 1234, false)))
        repository.setLocalTags(local, listOf("收藏"))
        repository.saveProgress(progress(local, "spine-1", 12, 0.4, Instant.ofEpochSecond(1)))
        val source = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("fixture.source")))
        val dormant = SmartRuleNode.Predicate(SmartPredicate.IsDormantSource)
        val updated = SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate)
        val rules = mapOf(
            "generic-reading" to SmartRuleNode.All(listOf(
                SmartRuleNode.Predicate(SmartPredicate.TagContains(MatchMode.ALL, setOf("收藏"))),
                SmartRuleNode.Predicate(SmartPredicate.ProgressIn(setOf(ProgressState.READING))),
            )),
            "remote-source" to source,
            "not-remote-source" to SmartRuleNode.Not(source),
            "remote-dormant" to dormant,
            "not-remote-dormant" to SmartRuleNode.Not(dormant),
            "remote-updated" to updated,
        )
        rules.forEach { (id, root) -> repository.createSmartCollection(LibraryCollection(id, CollectionKind.SMART, id, null, 0), SmartRule(root = root)) }
        listOf("generic-reading", "not-remote-source", "not-remote-dormant").forEach { id ->
            assertEquals(listOf(local), repository.collectionEntries(id).map { it.book.identity })
        }
        listOf("remote-source", "remote-dormant", "remote-updated").forEach { id -> assertTrue(repository.collectionEntries(id).isEmpty()) }
    }

    @Test
    fun detailDraftPinsAndJoinsExactlyOnceOrRollsBackTheWholeOperation() = runBlocking {
        val identity = BookIdentity.Remote("fixture.source", "new")
        val book = LibraryBook(identity, "Authoritative", Instant.EPOCH, Instant.EPOCH, author = "Author")
        val folder = LibraryCollection("draft", CollectionKind.MANUAL, "Novel", null, 0)
        var admitted = false
        val cancelled = runCatching {
            repository.createManualCollectionWithMemberships(folder, setOf(identity), book) {
                if (admitted) throw CancellationException("Detail retired before commit")
                admitted = true
            }
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertTrue(repository.collections().isEmpty())
        assertEquals(null, repository.book(identity))
        assertEquals(null, repository.libraryEntry(identity))
        assertTrue(repository.manualCollectionIds(identity).isEmpty())

        val first = async(Dispatchers.IO) { repository.createManualCollectionWithMemberships(folder, setOf(identity), book) }
        repository.createManualCollectionWithMemberships(folder, setOf(identity), book)
        first.await()
        assertEquals(listOf(identity), repository.collectionEntries(folder.collectionId).map { it.book.identity })
        assertTrue(requireNotNull(repository.libraryEntry(identity)).localMembership)
        assertTrue(runCatching {
            repository.createManualCollectionWithMemberships(folder.copy(title = "Other"), setOf(identity), book)
        }.isFailure)
        val other = book.copy(identity = BookIdentity.Remote("fixture.source", "other"))
        assertTrue(runCatching { repository.createManualCollectionWithMemberships(folder, setOf(other.identity), other) }.isFailure)
        assertEquals(null, repository.book(other.identity))
        repository.joinManualCollection(folder.collectionId, book.copy(title = "Stale")) {}
        assertEquals("Authoritative", repository.book(identity)?.title)
        assertEquals(listOf(folder), repository.collections())
    }

    @Test
    fun publicationDraftPinsExistingRecordWithoutRecreatingDeletedBooks() = runBlocking {
        val identity = BookIdentity.Local("f2b8ef64-9375-4fc1-b7c9-274b4beafed1")
        val book = LibraryBook(identity, "Local", Instant.EPOCH, Instant.EPOCH,
            localPublication = LocalPublicationMetadata(LocalPublicationFormat.EPUB, "a".repeat(64), 1234, false))
        val folder = LibraryCollection("local-draft", CollectionKind.MANUAL, "Offline", null, 0)
        assertTrue(runCatching { repository.createManualCollectionWithMemberships(folder, setOf(identity)) }.isFailure)
        assertTrue(repository.collections().isEmpty())
        repository.saveBook(book)
        repository.createManualCollectionWithMemberships(folder, setOf(identity))
        assertEquals(identity, repository.collectionEntries(folder.collectionId).single().book.identity)
        assertTrue(requireNotNull(repository.libraryEntry(identity)).localMembership)
        assertEquals(book.localPublication, repository.book(identity)?.localPublication)
    }

    @Test
    fun concurrentOppositeParentAssignmentsLeaveExactlyOneAcyclicDirection() = runBlocking {
        repository.createCollection(LibraryCollection("alpha", CollectionKind.MANUAL, "Alpha", null, 0))
        repository.createCollection(LibraryCollection("beta", CollectionKind.MANUAL, "Beta", null, 0))

        val results = concurrently(
            {
                runCatching {
                    repository.updateCollectionPresentation("alpha", "beta", 1)
                }
            },
            {
                runCatching {
                    repository.updateCollectionPresentation("beta", "alpha", 1)
                }
            },
        )

        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.any { it.exceptionOrNull() is IllegalArgumentException })
        val alphaParent = database.libraryDao().collection("alpha")?.parentCollectionId
        val betaParent = database.libraryDao().collection("beta")?.parentCollectionId
        assertTrue((alphaParent == "beta") xor (betaParent == "alpha"))
    }
    @Test
    fun smartCollectionEvaluatesTypedAstAgainstLiveRoomState() = runBlocking {
        val matching = BookIdentity.Remote("org.tsuyomi.wenku8", "smart-1")
        val excluded = BookIdentity.Remote("org.tsuyomi.other", "smart-2")
        repository.addToLibrary(LibraryBook(matching, "100% 奇幻", Instant.EPOCH, Instant.EPOCH))
        repository.addToLibrary(LibraryBook(excluded, "普通", Instant.EPOCH, Instant.EPOCH))
        repository.setLocalTags(matching, listOf("奇幻"))
        repository.saveProgress(
            ReadingProgress(
                matching,
                ReaderLocator(
                    document = DocumentIdentity(matching, "chapter"),
                    bookProgress = 0.5,
                    capturedAt = Instant.EPOCH.plusSeconds(1),
                ),
            ),
        )
        val rule = SmartRule(
            root = SmartRuleNode.All(
                listOf(
                    SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(matching.sourceId))),
                    SmartRuleNode.Predicate(SmartPredicate.TagContains(org.tsuyomi.shared.smartshelf.MatchMode.ALL, setOf("奇幻"))),
                    SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf("100%"))),
                    SmartRuleNode.Predicate(SmartPredicate.ProgressIn(setOf(ProgressState.READING))),
                ),
            ),
        )
        repository.createSmartCollection(
            LibraryCollection("smart", CollectionKind.SMART, "智能", null, 0, Instant.EPOCH, Instant.EPOCH),
            rule,
        )

        assertEquals(listOf(matching), repository.collectionEntries("smart", Instant.EPOCH.plusSeconds(10)).map { it.book.identity })
        assertTrue(repository.removeFromLibrary(matching))
        assertTrue(repository.collectionEntries("smart", Instant.EPOCH.plusSeconds(10)).isEmpty())
        assertTrue(repository.addToLibrary(LibraryBook(matching, "100% 奇幻", Instant.EPOCH, Instant.EPOCH)))
        repository.setLocalTags(matching, emptyList())
        assertTrue(repository.collectionEntries("smart", Instant.EPOCH.plusSeconds(10)).isEmpty())
    }

    @Test
    fun smartRulesMatchJsonEncodedAuthorsAndRemoteTagsLiterally() = runBlocking {
        val matching = BookIdentity.Remote("fixture.source", "encoded-match")
        val nearAuthor = BookIdentity.Remote("fixture.source", "encoded-near-author")
        val nearTag = BookIdentity.Remote("fixture.source", "encoded-near-tag")
        val author = "Ada \"Quoted\" \\ Backslash"
        val tag = "100%_literal"
        repository.addToLibrary(
            LibraryBook(
                matching,
                "Matching",
                Instant.EPOCH,
                Instant.EPOCH,
                authors = setOf(author),
                remoteTags = setOf(tag),
            ),
        )
        repository.addToLibrary(
            LibraryBook(
                nearAuthor,
                "Near author",
                Instant.EPOCH,
                Instant.EPOCH,
                authors = setOf("Ada \"Quoted\" / Backslash"),
            ),
        )
        repository.addToLibrary(
            LibraryBook(
                nearTag,
                "Near tag",
                Instant.EPOCH,
                Instant.EPOCH,
                remoteTags = setOf("100Axliteral"),
            ),
        )
        repository.createSmartCollection(
            LibraryCollection("encoded-author", CollectionKind.SMART, "Encoded author", null, 0),
            SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.AuthorContains(setOf(author)))),
        )
        repository.createSmartCollection(
            LibraryCollection("encoded-tag", CollectionKind.SMART, "Encoded tag", null, 0),
            SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.TagContains(MatchMode.ALL, setOf(tag)))),
        )

        assertEquals(listOf(matching), repository.collectionEntries("encoded-author").map { it.book.identity })
        assertEquals(listOf(matching), repository.collectionEntries("encoded-tag").map { it.book.identity })
    }

    @Test
    fun smartAuthorContainsMatchesSubstringWithoutMatchingJsonSyntax() = runBlocking {
        val ada = BookIdentity.Remote("fixture.source", "author-ada")
        val multi = BookIdentity.Remote("fixture.source", "author-multi")
        val trailingSlash = BookIdentity.Remote("fixture.source", "author-slash")
        val empty = BookIdentity.Remote("fixture.source", "author-empty")
        val literalPercent = BookIdentity.Remote("fixture.source", "author-percent")
        repository.addToLibrary(LibraryBook(ada, "Ada Book", Instant.EPOCH, Instant.EPOCH, authors = setOf("Ada Lovelace")))
        repository.addToLibrary(LibraryBook(multi, "Multi Book", Instant.EPOCH, Instant.EPOCH, authors = setOf("Alice", "Bob")))
        repository.addToLibrary(LibraryBook(trailingSlash, "Slash Book", Instant.EPOCH, Instant.EPOCH, authors = setOf("Foo\\")))
        repository.addToLibrary(LibraryBook(empty, "Empty Book", Instant.EPOCH, Instant.EPOCH, authors = emptySet()))
        repository.addToLibrary(LibraryBook(literalPercent, "Percent Book", Instant.EPOCH, Instant.EPOCH, authors = setOf("100%_Author")))

        suspend fun matches(id: String, terms: Set<String>): List<BookIdentity> {
            repository.createSmartCollection(
                LibraryCollection(id, CollectionKind.SMART, id, null, 0),
                SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.AuthorContains(terms))),
            )
            return repository.collectionEntries(id).map { it.book.identity }
        }

        assertEquals(listOf(ada), matches("author-sub", setOf("Ada")))
        assertEquals(listOf(ada), matches("author-last", setOf("lovelace")))
        assertEquals(listOf(multi), matches("author-second", setOf("Bob")))
        assertEquals(listOf(literalPercent), matches("author-like-escape", setOf("100%_")))
        assertTrue(matches("author-bracket-open", setOf("[")).isEmpty())
        assertTrue(matches("author-bracket-close", setOf("]")).isEmpty())
        assertTrue(matches("author-comma", setOf(",")).isEmpty())
        assertTrue(matches("author-quote", setOf("\"")).isEmpty())
    }

    @Test
    fun smartRulesIgnoreInvalidProgressAndRejectRulesOverTheSqlArgumentLimit() = runBlocking {
        val identity = BookIdentity.Remote("fixture.source", "invalid-smart-progress")
        repository.addToLibrary(LibraryBook(identity, "Invalid progress", Instant.EPOCH, Instant.EPOCH))
        database.libraryDao().insertProgressIfAbsent(
            ReadingProgressEntity(
                identity.storageKey,
                identity.sourceId,
                identity.remoteBookId,
                "chapter",
                null,
                "block",
                null,
                -1,
                null,
                1.0,
                Instant.EPOCH.epochSecond,
                Instant.EPOCH.nano,
            ),
        )
        fun progressRule(state: ProgressState) = SmartRule(
            root = SmartRuleNode.Predicate(SmartPredicate.ProgressIn(setOf(state))),
        )
        listOf(ProgressState.UNSTARTED, ProgressState.READING, ProgressState.FINISHED).forEach { state ->
            repository.createSmartCollection(
                LibraryCollection("progress-$state", CollectionKind.SMART, state.name, null, 0),
                progressRule(state),
            )
        }

        assertEquals(listOf(identity), repository.collectionEntries("progress-UNSTARTED").map { it.book.identity })
        assertTrue(repository.collectionEntries("progress-READING").isEmpty())
        assertTrue(repository.collectionEntries("progress-FINISHED").isEmpty())

        val tags = (1..64).mapTo(linkedSetOf()) { "tag-$it" }
        val overBudgetRule = SmartRule(
            root = SmartRuleNode.All(
                List(15) { SmartRuleNode.Predicate(SmartPredicate.TagContains(MatchMode.ALL, tags)) },
            ),
        )
        assertTrue(
            runCatching {
                repository.createSmartCollection(
                    LibraryCollection("over-budget", CollectionKind.SMART, "Over budget", null, 0),
                    overBudgetRule,
                )
            }.isFailure,
        )
        assertEquals(null, database.libraryDao().collection("over-budget"))
    }

    @Test
    fun sourceDependenciesFollowWholeRuleIncludingNegationAndZeroMatches() = runBlocking {
        val scope = UpdateResultScope.Owner("reader")
        val a = BookIdentity.Remote("fixture.a", "a")
        val b = BookIdentity.Remote("fixture.b", "b")
        for (id in listOf(a, b)) {
            repository.addToLibrary(LibraryBook(id, id.remoteBookId, Instant.EPOCH, Instant.EPOCH))
            database.updateDao().upsertUnresolved(UnresolvedUpdateEntity(
                id.sourceId, id.remoteBookId, scope.key, id.remoteBookId, "anchor",
                """[{"id":"new","title":"New"}]""", """["new"]""", "[]", null, 1, 0,
            ))
        }
        val aOnly = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(a.sourceId)))
        val bOnly = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(b.sourceId)))
        val u = SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate)
        val either = SmartRuleNode.Any(listOf(aOnly, SmartRuleNode.All(listOf(bOnly, u))))
        val tautology = SmartRuleNode.Any(listOf(u, SmartRuleNode.Not(u)))
        val impossible = SmartRuleNode.Not(tautology)
        val rules = mapOf("either" to either, "inverse" to SmartRuleNode.Not(either),
            "always" to tautology, "never" to impossible,
            "title" to SmartRuleNode.Any(listOf(SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf("a"))), u)))
        for ((id, root) in rules) {
            repository.createSmartCollection(LibraryCollection(id, CollectionKind.SMART, id, null, 0), SmartRule(root = root))
        }
        val scopes = mapOf(a.sourceId to scope, b.sourceId to scope)
        val deps = mutableSetOf<Pair<String, String>>()
        val counts = repository.smartCollectionCounts(rules.keys, Instant.EPOCH, scopes, emptyMap()) { id, source, retired, _ ->
            if (retired) deps.add(id to source)
        }
        assertEquals(mapOf("either" to 2, "inverse" to 0, "always" to 2, "never" to 0, "title" to 2), counts)
        for (id in rules.keys) {
            val baseline = repository.collectionEntries(id, updateScopes = scopes).map { it.book.identity }
            assertEquals(counts[id], baseline.size)
            for (source in scopes.keys) {
                val after = repository.collectionEntries(id, updateScopes = scopes - source).map { it.book.identity }
                assertEquals("$id retiring $source", baseline != after, (id to source) in deps)
            }
        }
        // Losing B's mirror cannot add a result. Ignoring its update while still
        // displaying that mirror can add one, even when the old count was zero.
        val mirror = LibraryBook(b, "b", Instant.EPOCH, Instant.EPOCH)
        repository.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(b.sourceId, "B",
            listOf(RemoteMirrorBookSnapshot(mirror, null)), emptyList(), Instant.EPOCH, durableOwner = "owner"))
        assertTrue(repository.removeFromLibrary(b))
        val owners = mapOf(b.sourceId to "owner")
        val reasons = mutableMapOf<String, Pair<Boolean, Boolean>>()
        val inverse = repository.smartCollectionCounts(setOf("inverse"), Instant.EPOCH, scopes, owners) { _, source, retired, updates ->
            reasons[source] = retired to updates
        }
        assertEquals(0, inverse["inverse"])
        assertEquals(mapOf(b.sourceId to (false to true)), reasons)
        assertEquals(listOf(b), repository.collectionEntries("inverse", Instant.EPOCH, scopes - b.sourceId, owners).map { it.book.identity })
    }

    @Test
    fun smartUpdateRulesUseOnlyAdmittedSourceScopesWithoutSpendingRuleBinds() = runBlocking {
        val a = UpdateResultScope.Owner("owner-a")
        val b = UpdateResultScope.Owner("owner-b")
        val public = UpdateResultScope.Public
        val own = BookIdentity.Remote("private.source", "own")
        val other = BookIdentity.Remote("private.source", "other")
        val open = BookIdentity.Remote("public.source", "open")
        val crossed = BookIdentity.Remote("public.source", "own")
        val quarantined = BookIdentity.Remote("public.source", "quarantined")
        val spoofedPublic = BookIdentity.Remote("private.source", "wrong-public")
        val unpinned = BookIdentity.Remote("private.source", "unpinned")
        val pinned = setOf(own, other, open, crossed, quarantined, spoofedPublic)
        pinned.forEach { repository.addToLibrary(LibraryBook(it, it.remoteBookId, Instant.EPOCH, Instant.EPOCH)) }
        repository.saveBook(LibraryBook(unpinned, "Unpinned", Instant.EPOCH, Instant.EPOCH))
        listOf(own to a.key, other to b.key, open to public.key, crossed to a.key,
            quarantined to "LEGACY_UNOWNED", spoofedPublic to public.key, unpinned to a.key,
        ).forEach { (book, scope) ->
            database.updateDao().upsertUnresolved(UnresolvedUpdateEntity(
                book.sourceId, book.remoteBookId, scope, book.remoteBookId, "anchor",
                """[{"id":"new","title":"New"}]""", """["new"]""", "[]", null, 1, 0,
            ))
        }

        val atom = SmartRuleNode.Predicate(SmartPredicate.HasUnresolvedUpdate)
        val bothSources = setOf(own.sourceId, open.sourceId)
        val filters = List(14) {
            SmartRuleNode.Predicate(SmartPredicate.SourceIn(bothSources + (1..62).map { "unused-$it" }))
        } + SmartRuleNode.Predicate(SmartPredicate.SourceIn(bothSources + setOf("unused-a", "unused-b")))
        val positive = SmartRule(root = SmartRuleNode.All(filters + atom))
        val negative = SmartRule(root = SmartRuleNode.All(filters + SmartRuleNode.Not(atom)))
        for ((id, rule) in listOf("updates" to positive, "not-updates" to negative)) {
            assertEquals(900, SmartShelfQueryCompiler.compile(rule, Instant.EPOCH).argCount)
            repository.createSmartCollection(LibraryCollection(id, CollectionKind.SMART, id, null, 0), rule)
        }
        suspend fun members(id: String, scopes: Map<String, UpdateResultScope> = emptyMap()) =
            repository.collectionEntries(id, updateScopes = scopes).map { it.book.identity }.toSet()

        val ownerA = (1..120).associate { "extra-$it" to a } + mapOf(own.sourceId to a, open.sourceId to public)
        val ownerB = mapOf(own.sourceId to b, open.sourceId to public)
        val ids = setOf("updates", "not-updates")
        assertEquals(mapOf("updates" to 2, "not-updates" to 4),
            repository.smartCollectionCounts(ids, Instant.EPOCH, ownerA, emptyMap()))
        assertEquals(setOf(own, open), members("updates", ownerA))
        assertEquals(pinned - setOf(own, open), members("not-updates", ownerA))
        val onlyOwn = SmartRule(root = SmartRuleNode.All(listOf(
            SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(own.sourceId))),
            SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf("own"))),
            SmartRuleNode.Not(atom),
        )))
        repository.createSmartCollection(LibraryCollection("negative", CollectionKind.SMART, "Negative", null, 2), onlyOwn)
        val dependencies = mutableSetOf<String>()
        val negativeIds = setOf("negative")
        val before = repository.smartCollectionCounts(negativeIds, Instant.EPOCH, ownerA, emptyMap()) { _, source, retired, _ ->
            if (retired) dependencies.add(source)
        }
        assertEquals(0, before["negative"])
        assertEquals(setOf(own.sourceId), dependencies)
        assertEquals(setOf(own), members("negative", ownerA - own.sourceId))
        assertEquals(setOf(other, open), members("updates", ownerB))
        assertEquals(pinned - setOf(other, open), members("not-updates", ownerB))
        assertEquals(emptySet<BookIdentity>(), members("updates"))
        assertEquals(pinned, members("not-updates"))

        val concurrentA = async(Dispatchers.Default) { members("updates", ownerA) }
        val concurrentB = async(Dispatchers.Default) { members("updates", ownerB) }
        assertEquals(setOf(own, open), concurrentA.await())
        assertEquals(setOf(other, open), concurrentB.await())

        // Roll back after consuming a scoped query, then reuse the writer with no admitted scopes.
        val aborted = runCatching {
            database.withTransaction {
                assertEquals(setOf(own, open), members("updates", ownerA))
                assertEquals(2, repository.smartCollectionCounts(ids, Instant.EPOCH, ownerA, emptyMap())["updates"])
                throw CancellationException("abort scoped query transaction")
            }
        }
        assertTrue(aborted.exceptionOrNull() is CancellationException)
        assertEquals(0, repository.smartCollectionCounts(ids, Instant.EPOCH, emptyMap(), emptyMap())["updates"])
        assertEquals(emptySet<BookIdentity>(), members("updates"))
        assertEquals(setOf(other, open), members("updates", ownerB))
    }

    @Test
    fun deletionPreviewAndReparentPreserveNearestParentOrderAndBookRecord() = runBlocking {
        val book = LibraryBook(BookIdentity.Remote("source", "member"), "Book", Instant.EPOCH, Instant.EPOCH)
        repository.addToLibrary(book)
        repository.createCollection(LibraryCollection("grandparent", CollectionKind.MANUAL, "Grandparent", null, 0))
        repository.createCollection(LibraryCollection("parent", CollectionKind.MANUAL, "Parent", "grandparent", 10))
        repository.createCollection(LibraryCollection("former-sibling", CollectionKind.MANUAL, "Former sibling", "grandparent", 30))
        repository.createCollection(LibraryCollection("root", CollectionKind.MANUAL, "Root", null, 5))
        repository.createCollection(LibraryCollection("child-b", CollectionKind.MANUAL, "Child B", "parent", 7))
        repository.createManualCollectionWithMemberships(
            LibraryCollection("child-a", CollectionKind.MANUAL, "Child A", "parent", 7), setOf(book.identity),
        )
        val plan = repository.previewCollectionDeletion(setOf("parent"), CollectionDeletionPolicy.REPARENT_CHILDREN)
        assertEquals(1, plan.folderCount)
        assertEquals(0, plan.membershipCount)
        assertEquals("parent", repository.collections().first { it.collectionId == "child-a" }.parentCollectionId)
        assertTrue(repository.deleteCollections(plan))

        val rows = repository.collections().associateBy { it.collectionId }
        assertFalse("parent" in rows)
        assertEquals("grandparent", rows.getValue("child-a").parentCollectionId)
        assertEquals("grandparent", rows.getValue("child-b").parentCollectionId)
        assertEquals(0L, rows.getValue("child-a").displayOrder)
        assertEquals(1L, rows.getValue("child-b").displayOrder)
        assertEquals(2L, rows.getValue("former-sibling").displayOrder)
        assertEquals(5L, rows.getValue("root").displayOrder)
        assertEquals(listOf(book.identity), repository.collectionEntries("child-a").map { it.book.identity })
        assertEquals("Book", repository.book(book.identity)?.title)
    }

    @Test
    fun overlappingBatchSubtreeDeletionIsAtomicAndLeavesBooksIntact() = runBlocking {
        val identity = BookIdentity.Remote("source", "member")
        repository.addToLibrary(LibraryBook(identity, "Book", Instant.EPOCH, Instant.EPOCH))
        repository.createCollection(LibraryCollection("parent", CollectionKind.MANUAL, "Parent", null, 0))
        repository.createManualCollectionWithMemberships(
            LibraryCollection("child", CollectionKind.MANUAL, "Child", "parent", 0), setOf(identity),
        )
        repository.createCollection(LibraryCollection("sibling", CollectionKind.MANUAL, "Sibling", null, 1))
        val plan = repository.previewCollectionDeletion(setOf("parent", "child"), CollectionDeletionPolicy.DELETE_SUBTREES)
        assertEquals(2, plan.folderCount)
        assertEquals(1, plan.membershipCount)
        // Preview and cancel perform no mutation; a stale preview cannot silently delete changed memberships.
        assertEquals(3, repository.collections().size)
        assertEquals(listOf(identity), repository.collectionEntries("child").map { it.book.identity })
        val late = BookIdentity.Remote("source", "late")
        repository.addToLibrary(LibraryBook(late, "Late", Instant.EPOCH, Instant.EPOCH))
        assertTrue(repository.addManualMembership("child", late))
        assertFalse(repository.deleteCollections(plan))
        assertEquals(3, repository.collections().size)
        val currentPlan = repository.previewCollectionDeletion(setOf("parent", "child"), CollectionDeletionPolicy.DELETE_SUBTREES)
        assertEquals(2, currentPlan.membershipCount)
        assertTrue(repository.deleteCollections(currentPlan))
        assertEquals(listOf("sibling"), repository.collections().map { it.collectionId })
        assertEquals(0L, repository.collections().single().displayOrder)
        assertEquals(emptySet<String>(), repository.manualCollectionIds(identity))
        assertEquals("Book", repository.book(identity)?.title)
        assertEquals("Late", repository.book(late)?.title)
    }

    @Test
    fun overlappingBatchReparentPromotesOnlySurvivorsInOriginalOrder() = runBlocking {
        val identity = BookIdentity.Remote("source", "survivor")
        repository.addToLibrary(LibraryBook(identity, "Survivor", Instant.EPOCH, Instant.EPOCH))
        repository.createCollection(LibraryCollection("parent", CollectionKind.MANUAL, "Parent", null, 0))
        repository.createCollection(LibraryCollection("child", CollectionKind.MANUAL, "Child", "parent", 0))
        repository.createManualCollectionWithMemberships(
            LibraryCollection("grandchild", CollectionKind.MANUAL, "Grandchild", "child", 0), setOf(identity),
        )
        repository.createCollection(LibraryCollection("sibling", CollectionKind.MANUAL, "Sibling", null, 1))
        val plan = repository.previewCollectionDeletion(
            setOf("child", "parent"), CollectionDeletionPolicy.REPARENT_CHILDREN,
        )
        assertEquals(2, plan.folderCount)
        assertEquals(0, plan.membershipCount)
        assertTrue(repository.deleteCollections(plan))
        val survivors = repository.collections()
        assertEquals(listOf("grandchild", "sibling"), survivors.map { it.collectionId })
        assertEquals(null, survivors.first().parentCollectionId)
        assertEquals(0L, survivors.first().displayOrder)
        assertEquals(listOf(identity), repository.collectionEntries("grandchild").map { it.book.identity })
    }

    @Test
    fun smartRuleUpdatePreservesIdentityAndRejectsManualConversion() = runBlocking {
        val identity = BookIdentity.Remote("source", "match")
        repository.addToLibrary(LibraryBook(identity, "Book", Instant.EPOCH, Instant.EPOCH))
        val initial = SmartRule(root = SmartRuleNode.All(listOf(
            SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("other"))),
        )))
        repository.createSmartCollection(LibraryCollection("smart", CollectionKind.SMART, "Old", null, 0), initial)
        val replacement = SmartRule(root = SmartRuleNode.All(listOf(
            SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf("source"))),
        )))
        repository.updateSmartCollection("smart", "New", replacement)
        assertEquals("New", repository.collections().single().title)
        assertEquals(replacement, repository.smartRule("smart"))
        assertEquals(listOf(identity), repository.collectionEntries("smart").map { it.book.identity })
        repository.createCollection(LibraryCollection("manual", CollectionKind.MANUAL, "Manual", null, 1))
        assertTrue(runCatching { repository.updateSmartCollection("manual", "Never", replacement) }.isFailure)
        assertEquals(CollectionKind.MANUAL, repository.collections().first { it.collectionId == "manual" }.kind)
    }

    @Test
    fun smartShelfIncludesActiveOwnerMirrorMembersDeduplicatesSupportsNormalizedTagsAnd900Args() = runBlocking {
        val ownerA = "pub/account-a"
        val ownerB = "pub/account-b"
        val now = Instant.ofEpochSecond(1_700_000_000L)
        val bothId = BookIdentity.Remote("src.esj", "both")
        val mirrorOnlyId = BookIdentity.Remote("src.esj", "mirror-only")
        val otherOwnerId = BookIdentity.Remote("src.esj", "owner-b-book")

        repository.addToLibrary(LibraryBook(bothId, "Both Local And Mirror", now.minusSeconds(10 * 86_400L), now))
        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId = "src.esj",
                sourceName = "ESJ",
                books = listOf(
                    RemoteMirrorBookSnapshot(LibraryBook(bothId, "Both Local And Mirror", now, now), null),
                    RemoteMirrorBookSnapshot(LibraryBook(mirrorOnlyId, "Mirror Only Unrated", now, now), null),
                ),
                targets = emptyList(),
                updatedAt = now.minusSeconds(2 * 86_400L),
                durableOwner = ownerA,
            ),
        )
        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId = "src.esj",
                sourceName = "ESJ",
                books = listOf(
                    RemoteMirrorBookSnapshot(LibraryBook(otherOwnerId, "Owner B Secret", now, now), null),
                ),
                targets = emptyList(),
                updatedAt = now,
                durableOwner = ownerB,
            ),
        )
        // A retained local date still precedes the newer mirror observation after unpin.
        repository.addToLibrary(LibraryBook(mirrorOnlyId, "Mirror Only Unrated", now.minusSeconds(3 * 86_400L), now))
        assertTrue(repository.removeFromLibrary(mirrorOnlyId))
        repository.setLocalTags(mirrorOnlyId, listOf("  ＦｕｌｌＷｉｄｔｈ  Tag "))
        assertFalse(requireNotNull(repository.libraryEntry(mirrorOnlyId)).localMembership)
        assertEquals(listOf(bothId), repository.libraryEntries().map { it.book.identity })

        // NOT(RatingBetween(3, 5)) matches unrated mirror-only book (two-valued nullable atomic) and deduplicates `bothId`.
        val unratedRule = SmartRule(root = SmartRuleNode.Not(SmartRuleNode.Predicate(SmartPredicate.RatingBetween(3.0, 5.0))))
        repository.createSmartCollection(LibraryCollection("smart-unrated", CollectionKind.SMART, "Unrated", null, 0), unratedRule)
        val activeA = mapOf("src.esj" to ownerA)
        assertEquals(setOf(bothId, mirrorOnlyId), repository.collectionEntries("smart-unrated", now, activeMirrorOwners = activeA).map { it.book.identity }.toSet())
        assertEquals(2, repository.collectionEntries("smart-unrated", now, activeMirrorOwners = activeA).size)
        // Empty owner scope returns local pins only, never leaking ownerA or ownerB.
        assertEquals(listOf(bothId), repository.collectionEntries("smart-unrated", now, activeMirrorOwners = emptyMap()).map { it.book.identity })

        // The pinned and unpinned entries both use their local dates (10 and 3 days).
        val recentRule = SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.AddedWithinDays(5)))
        repository.createSmartCollection(LibraryCollection("smart-recent", CollectionKind.SMART, "Recent", null, 1), recentRule)
        assertEquals(listOf(mirrorOnlyId), repository.collectionEntries("smart-recent", now, activeMirrorOwners = activeA).map { it.book.identity })

        // Normalized NFKC/lowercase local tag lookup matches unpinned mirror-only book.
        val tagRule = SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.TagContains(MatchMode.ANY, setOf("fullwidth tag"))))
        repository.createSmartCollection(LibraryCollection("smart-tag", CollectionKind.SMART, "Tag", null, 2), tagRule)
        assertEquals(listOf(mirrorOnlyId), repository.collectionEntries("smart-tag", now, activeMirrorOwners = activeA).map { it.book.identity })

        // Full 900-argument rule (14x64 + 4 = 900 args, 16 nodes) succeeds alongside 150 active mirror owners via TEMP table (>999 SQLite param cap).
        val sourceChunks = ((1..899).map { "pad.$it" } + "src.esj").chunked(64).map {
            SmartRuleNode.Predicate(SmartPredicate.SourceIn(it.toCollection(linkedSetOf())))
        }
        val fullBudgetRule = SmartRule(root = SmartRuleNode.Any(sourceChunks))
        repository.createSmartCollection(LibraryCollection("smart-900", CollectionKind.SMART, "900", null, 3), fullBudgetRule)
        val manyOwners = buildMap {
            put("src.esj", ownerA)
            for (i in 1..149) put("pad.owner.$i", "pub/owner-$i")
        }
        assertEquals(setOf(bothId, mirrorOnlyId), repository.collectionEntries("smart-900", now, activeMirrorOwners = manyOwners).map { it.book.identity }.toSet())
        val wide = SmartRule(root = SmartRuleNode.Not(SmartRuleNode.Not(SmartRuleNode.Any(
            (1..900).chunked(64).map { terms -> SmartRuleNode.Predicate(
                SmartPredicate.AuthorContains(terms.mapTo(linkedSetOf()) { "no-author-$it" })) },
        ))))
        assertEquals(900, SmartShelfQueryCompiler.compile(wide, now).argCount)
        repository.createSmartCollection(LibraryCollection("wide", CollectionKind.SMART, "Wide", null, 4), wide)
        assertEquals(0, repository.smartCollectionCounts(setOf("wide"), now, emptyMap(), manyOwners)["wide"])
        assertTrue(repository.collectionEntries("wide", now, activeMirrorOwners = manyOwners).isEmpty())
        val smartIds = setOf("smart-900", "smart-tag", "smart-recent", "smart-unrated")
        assertEquals(mapOf("smart-900" to 2, "smart-tag" to 1, "smart-recent" to 1, "smart-unrated" to 2),
            repository.smartCollectionCounts(smartIds, now, emptyMap(), manyOwners))
        val expiry = now.plusSeconds(2 * 86_400L + 1)
        assertEquals(expiry, repository.nextSmartRuleExpiry(smartIds, now, manyOwners))
        assertEquals(1, repository.smartCollectionCounts(smartIds, expiry.minusNanos(1), emptyMap(), manyOwners)["smart-recent"])
        assertEquals(0, repository.smartCollectionCounts(smartIds, expiry, emptyMap(), manyOwners)["smart-recent"])
        assertEquals(null, repository.nextSmartRuleExpiry(smartIds, expiry, manyOwners))
        assertEquals(null, repository.nextSmartRuleExpiry(smartIds, now, emptyMap()))
        val mirror = repository.activeMirrorEntries(manyOwners)
        assertEquals(listOf(bothId, mirrorOnlyId), mirror.map { it.book.identity })
        assertEquals(now.minusSeconds(10 * 86_400L), mirror.first().libraryAddedAt)
        assertEquals(now.minusSeconds(3 * 86_400L), mirror.last().libraryAddedAt)
        assertEquals(mirror, repository.collectionEntries("smart-900", now, activeMirrorOwners = manyOwners))
    }

    @Test
    fun bindingBatchesMatchNullableAlignmentAndNeverSubstituteAnotherActor() = runBlocking {
        repository.ensureRemoteMirrorBinding("z.source", "Z", "owner")
        repository.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest("a.source", "A", emptyList(), emptyList(),
            Instant.EPOCH, "owner"), mirrorAlignment = "era")
        val readers = buildMap {
            put("z.source", ReadableMirrorOwner("owner"))
            repeat(299) { put("unused.$it", ReadableMirrorOwner("unused")) }
            put("a.source", ReadableMirrorOwner("owner", "era"))
        }
        assertEquals(listOf("a.source", "z.source"), repository.remoteMirrorBindings(readers).map { it.sourceId })
        assertTrue(repository.remoteMirrorBindings(mapOf(
            "z.source" to ReadableMirrorOwner("other"), "a.source" to ReadableMirrorOwner("owner"),
        )).isEmpty())
    }

    @Test
    fun negatedTimeAtomsExpireIndependentlyEvenWhenNoBooksCurrentlyMatch() = runBlocking {
        val now = Instant.ofEpochSecond(1_700_000_000)
        val id = BookIdentity.Remote("fixture.source", "clock")
        repository.addToLibrary(LibraryBook(id, "Clock", now, now.minusSeconds(86_400L - 10)))
        repository.saveProgress(progress(id, "chapter", 1, 0.1, now.minusSeconds(86_400)))
        val rule = SmartRule(root = SmartRuleNode.Not(SmartRuleNode.Any(listOf(
            SmartRuleNode.Predicate(SmartPredicate.LastReadWithinDays(1)),
            SmartRuleNode.Predicate(SmartPredicate.MetadataUpdatedWithinDays(1)),
        ))))
        repository.createSmartCollection(LibraryCollection("clock", CollectionKind.SMART, "Clock", null, 0), rule)
        val ids = setOf("clock")
        assertEquals(now.plusSeconds(1), repository.nextSmartRuleExpiry(ids, now, emptyMap()))
        assertEquals(now.plusSeconds(11), repository.nextSmartRuleExpiry(ids, now.plusSeconds(1), emptyMap()))
        assertEquals(0, repository.smartCollectionCounts(ids, now.plusSeconds(10), emptyMap(), emptyMap())["clock"])
        assertEquals(1, repository.smartCollectionCounts(ids, now.plusSeconds(11), emptyMap(), emptyMap())["clock"])
        assertEquals(null, repository.nextSmartRuleExpiry(ids, now.plusSeconds(11), emptyMap()))
    }
}
