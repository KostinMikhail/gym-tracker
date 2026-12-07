package com.gym.tracker.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gym.tracker.backup.GitHubBackup
import com.gym.tracker.backup.GitHubClient
import com.gym.tracker.backup.GitHubError
import com.gym.tracker.backup.TokenCipher
import com.gym.tracker.data.db.Feel
import com.gym.tracker.data.db.GymDatabase
import com.gym.tracker.domain.backup.HistoryCsvExporter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.time.LocalDate

/** Снимок истории из настоящей БД и вызовы «журнал изменился» из репозитория. */
@RunWith(AndroidJUnit4::class)
class HistoryBackupRepositoryTest {
    @get:Rule val tempFolder = TemporaryFolder()
    private lateinit var db: GymDatabase
    private lateinit var repo: GymRepository
    private var time = 1_000_000L
    private var changes = 0

    @Before
    fun setUp() {
        db = GymDatabase.build(ApplicationProvider.getApplicationContext(), inMemory = true)
        repo = GymRepository(db, clock = { time++ }, onHistoryChanged = { changes++ })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun malformedTokenLeavesTheSavedWorkoutInRoom() = runTest {
        val template = db.templateDao().getTemplates().first()
        val slot = db.templateDao().getSlots(template.id).first { it.favoriteExerciseId != null }
        val session = repo.startSession(template.id, LocalDate.of(2026, 11, 20))
        val entry = repo.saveEntry(null, session, slot.id, slot.favoriteExerciseId!!, 3, 12, 22.5, Feel.EASY)
        val before = repo.historyRows()
        assertEquals(entry, before.single().entryId)

        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            tempFolder.root.resolve("backup.preferences_pb")
        }
        val prefs = BackupPreferences(store, object : TokenCipher {
            override fun encrypt(plain: String) = plain.reversed()
            override fun decrypt(cipherText: String) = cipherText.reversed()
        })
        prefs.setConfig("me/gym-data", "test\ntoken")
        MockWebServer().use { server ->
            val backup = GitHubBackup(repo::historyRows, prefs, GitHubClient(baseUrl = server.url("/")))
            assertEquals(GitHubBackup.Outcome.FAILED, backup.upload(verifyRemote = true))
            assertEquals(GitHubError.Kind.BAD_TOKEN.name, prefs.status.first().errorCode)
            assertEquals(0, server.requestCount)
        }
        assertEquals(before, repo.historyRows())
    }

    @Test
    fun historyRowsReflectCurrentDataAndChangesAreSignalled() = runTest {
        val template = db.templateDao().getTemplates().first { it.name == "Фулбади А" }
        val slots = db.templateDao().getSlots(template.id)
        val chest = slots.first { it.name == "Грудь" }
        val legs = slots.first { it.name == "Жим ногами" }
        val session = repo.startSession(template.id, LocalDate.of(2026, 11, 20))
        assertEquals(0, changes) // пустая тренировка журнал не меняет

        val e1 = repo.saveEntry(null, session, chest.id, chest.favoriteExerciseId!!, 3, 12, 22.5, Feel.EASY)
        repo.saveEntry(null, session, legs.id, legs.favoriteExerciseId!!, 4, 10, 100.0, Feel.HARD)
        assertEquals(2, changes)

        var csv = HistoryCsvExporter.build(repo.historyRows()).trimEnd().lines()
        assertEquals(3, csv.size)
        // Жим ногами — первый слот шаблона, поэтому идёт раньше груди, хотя записан позже.
        assertTrue(csv[1].startsWith("2026-11-20,Фулбади А,Жим ногами,"))
        assertTrue(csv[2].contains(",Грудь,") && csv[2].contains(",22.5,Легко,$session,$e1"))

        // Переименование упражнения попадает в снимок.
        assertEquals(GymRepository.UpdateResult.OK, repo.updateExercise(chest.favoriteExerciseId!!, "Жим в Хаммере", 3, 12))
        assertEquals(3, changes)
        csv = HistoryCsvExporter.build(repo.historyRows()).trimEnd().lines()
        assertTrue(csv[2].contains(",Жим в Хаммере,"))

        repo.saveEntry(e1, session, chest.id, chest.favoriteExerciseId!!, 3, 12, 25.0, Feel.NORMAL)
        repo.finishSession(session)
        repo.deleteEntry(e1)
        assertEquals(6, changes)
        assertEquals(1, repo.historyRows().size)

        repo.deleteSession(session)
        assertEquals(7, changes)
        assertEquals(0, repo.historyRows().size)
    }
}
