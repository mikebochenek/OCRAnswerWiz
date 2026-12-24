package com.example.myapplication_answering.viewmodel

import android.app.Application
import android.content.SharedPreferences
import com.example.myapplication_answering.api.GeminiService
import com.example.myapplication_answering.ocr.OcrResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FakeGeminiService(
    private val delayMs: Long = 0L,
    private val shouldFail: Boolean = false,
    private val answerText: String = "42 is the answer."
) : GeminiService() {
    override suspend fun getAnswer(question: String, options: List<String>): Result<String> {
        if (delayMs > 0) {
            delay(delayMs)
        }
        return if (shouldFail) {
            Result.failure(Exception("API error"))
        } else {
            Result.success(answerText)
        }
    }
}

class InMemorySharedPreferences : SharedPreferences {
    private val map = mutableMapOf<String, Any>()
    private val editor = InMemoryEditor(map)

    override fun getAll(): MutableMap<String, *> = map
    override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
    override fun contains(key: String?): Boolean = map.containsKey(key)
    override fun edit(): SharedPreferences.Editor = editor
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    class InMemoryEditor(private val map: MutableMap<String, Any>) : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor { value?.let { map[key!!] = it }; return this }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { return this }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor { map[key!!] = value; return this }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor { map[key!!] = value; return this }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { map[key!!] = value; return this }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { map[key!!] = value; return this }
        override fun remove(key: String?): SharedPreferences.Editor { map.remove(key); return this }
        override fun clear(): SharedPreferences.Editor { map.clear(); return this }
        override fun apply() {}
        override fun commit(): Boolean = true
    }
}

class FakeApplication(val prefs: SharedPreferences) : Application() {
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        return prefs
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var fakePrefs: InMemorySharedPreferences
    private lateinit var app: FakeApplication
    private val sampleResult = OcrResult("What is 2+2?", listOf("4", "5"), "What is 2+2? 4 5")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakePrefs = InMemorySharedPreferences()
        app = FakeApplication(fakePrefs)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun initialAverage_withNoHistory_returnsNA() {
        val viewModel = MainViewModel(app, FakeGeminiService())
        assertEquals("N/A", viewModel.averageResponseTime.value)
        assertEquals(0, viewModel.answerCount.value)
    }

    @Test
    fun initialAverage_withOldRequestsOnly_returnsNA() {
        // Simulate an upgraded app user with old requests (successful_answers_count = 5) but 0 tracked requests
        fakePrefs.edit().putInt("successful_answers_count", 5).apply()

        val viewModel = MainViewModel(app, FakeGeminiService())
        assertEquals("N/A", viewModel.averageResponseTime.value)
        assertEquals(5, viewModel.answerCount.value)
    }

    @Test
    fun cancelGeminiRequest_resetsState_andExcludesFromRunningAverage() = runTest(testDispatcher) {
        val fakeService = FakeGeminiService(delayMs = 5000L)
        val viewModel = MainViewModel(app, fakeService)

        // Set state to Success with null answer and trigger retry
        viewModel.retryWithResultForTesting(sampleResult)

        advanceTimeBy(1000)
        viewModel.cancelGeminiRequest()
        testDispatcher.scheduler.advanceUntilIdle()

        val uiState = viewModel.uiState.value
        assertTrue(uiState is MainViewModel.UiState.Error)
        assertEquals("Request cancelled by user", (uiState as MainViewModel.UiState.Error).message)

        // Average response time must still be N/A because cancelled requests are excluded
        assertEquals("N/A", viewModel.averageResponseTime.value)
        assertEquals(0, viewModel.elapsedTimeSeconds.value)
    }

    @Test
    fun successfulRequest_recordsResponseTime_andUpdatesAverage() = runTest(testDispatcher) {
        val fakeService = FakeGeminiService(delayMs = 2000L)
        val viewModel = MainViewModel(app, fakeService)

        viewModel.retryWithResultForTesting(sampleResult)

        advanceTimeBy(2500)
        testDispatcher.scheduler.advanceUntilIdle()

        val uiState = viewModel.uiState.value
        assertTrue(uiState is MainViewModel.UiState.Success)
        assertEquals("42 is the answer.", (uiState as MainViewModel.UiState.Success).geminiAnswer)

        // 1 successful tracked request, count is 1
        assertEquals(1, viewModel.answerCount.value)
        // Average should be non-N/A
        assertTrue(viewModel.averageResponseTime.value != "N/A")
        assertTrue(viewModel.averageResponseTime.value.endsWith("s"))
    }

    @Test
    fun requestTimeout_setsErrorState() = runTest(testDispatcher) {
        val fakeService = FakeGeminiService(delayMs = 35_000L)
        val viewModel = MainViewModel(app, fakeService)

        viewModel.retryWithResultForTesting(sampleResult)

        advanceTimeBy(30_500L)
        testDispatcher.scheduler.advanceUntilIdle()

        val uiState = viewModel.uiState.value
        assertTrue(uiState is MainViewModel.UiState.Error)
        assertEquals("Request timed out", (uiState as MainViewModel.UiState.Error).message)
    }
}
