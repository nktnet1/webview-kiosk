package uk.nktnet.webviewkiosk.config

import android.app.Application
import androidx.room.Room
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryRepository

class HistoryTestApplication : Application() {
    internal var historyWorker = Executor { it.run() }

    override fun onCreate() {
        super.onCreate()
        HistoryRepository.testFactory = { context ->
            val direct = Executor { it.run() }
            HistoryRepository(
                context = context,
                databaseFactory = {
                    Room.inMemoryDatabaseBuilder(
                            context,
                            WebviewKioskDatabase::class.java,
                        )
                        .allowMainThreadQueries()
                        .setQueryExecutor(direct)
                        .setTransactionExecutor(direct)
                        .build()
                },
                worker = { historyWorker.execute(it) },
                main = direct,
                reportError = { throw AssertionError("History storage failed", it) },
            )
        }
    }
}

// Preserve the existing navigation fixtures without exposing whole-stack reads
// or bulk replacement through the production SystemSettings API.
internal var SystemSettings.historyStack: List<HistoryEntry>
    get() = runBlocking {
        val snapshot = history.state.value
        if (snapshot.count == 0) {
            emptyList()
        } else {
            history.page(0, snapshot.count, snapshot.revision).await().mapNotNull {
                history.entry(it, snapshot.revision).await()
            }
        }
    }
    set(value) {
        history.replaceForTest(value, history.state.value.index)
    }

internal var SystemSettings.historyIndex: Int
    get() = history.state.value.index
    set(value) {
        history.replaceForTest(historyStack, value)
    }
