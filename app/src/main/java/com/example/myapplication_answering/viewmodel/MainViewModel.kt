package com.example.myapplication_answering.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.myapplication_answering.api.GeminiService
import com.example.myapplication_answering.ocr.OcrResult
import com.example.myapplication_answering.ocr.TextRecognitionService
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.myapplication_answering.worker.ImageUploadWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Locale

class MainViewModel @JvmOverloads constructor(
    application: Application,
    geminiService: GeminiService = GeminiService(),
    private val textRecognitionService: TextRecognitionService = TextRecognitionService(application)
) : AndroidViewModel(application) {
    private val sharedPreferences = application.getSharedPreferences("ocr_prefs", Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow<UiState>(UiState.Idle)
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val _imageUri = MutableStateFlow<Uri?>(null)
    val imageUri = _imageUri.asStateFlow()

    private val _answerCount = MutableStateFlow(sharedPreferences.getInt(KEY_SUCCESSFUL_ANSWERS_COUNT, 0))
    val answerCount: StateFlow<Int> = _answerCount.asStateFlow()

    private val _selectedModel = MutableStateFlow(
        sharedPreferences.getString(KEY_SELECTED_MODEL, "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
    )
    val selectedModel: StateFlow<String> = _selectedModel.asStateFlow()

    private var activeGeminiService: GeminiService = if (geminiService::class == GeminiService::class) {
        GeminiService(_selectedModel.value)
    } else {
        geminiService
    }

    fun setModel(modelName: String) {
        _selectedModel.value = modelName
        sharedPreferences.edit().putString(KEY_SELECTED_MODEL, modelName).apply()
        activeGeminiService = GeminiService(modelName)
    }

    private val _elapsedTimeSeconds = MutableStateFlow(0L)
    val elapsedTimeSeconds: StateFlow<Long> = _elapsedTimeSeconds.asStateFlow()

    private val _averageResponseTime = MutableStateFlow(calculateInitialAverage())
    val averageResponseTime: StateFlow<String> = _averageResponseTime.asStateFlow()

    private var geminiJob: Job? = null
    private var timerJob: Job? = null

    companion object {
        private const val KEY_SUCCESSFUL_ANSWERS_COUNT = "successful_answers_count"
        private const val KEY_TRACKED_ANSWERS_COUNT = "tracked_answers_count"
        private const val KEY_TOTAL_RESPONSE_TIME_MS = "total_response_time_ms"
        private const val KEY_SELECTED_MODEL = "selected_model"

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val application = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as Application
                MainViewModel(application)
            }
        }
    }

    private fun calculateInitialAverage(): String {
        val trackedCount = sharedPreferences.getInt(KEY_TRACKED_ANSWERS_COUNT, 0)
        val totalTimeMs = sharedPreferences.getLong(KEY_TOTAL_RESPONSE_TIME_MS, 0L)
        return if (trackedCount > 0) {
            val avgSec = (totalTimeMs.toDouble() / trackedCount) / 1000.0
            String.format(Locale.US, "%.1fs", avgSec)
        } else {
            "N/A"
        }
    }

    private fun incrementAnswerCount() {
        val newCount = _answerCount.value + 1
        _answerCount.value = newCount
        sharedPreferences.edit().putInt(KEY_SUCCESSFUL_ANSWERS_COUNT, newCount).apply()
    }

    private fun recordResponseTime(durationMs: Long) {
        val currentTrackedCount = sharedPreferences.getInt(KEY_TRACKED_ANSWERS_COUNT, 0) + 1
        val currentTotalTimeMs = sharedPreferences.getLong(KEY_TOTAL_RESPONSE_TIME_MS, 0L) + durationMs
        sharedPreferences.edit()
            .putInt(KEY_TRACKED_ANSWERS_COUNT, currentTrackedCount)
            .putLong(KEY_TOTAL_RESPONSE_TIME_MS, currentTotalTimeMs)
            .apply()

        val avgSec = (currentTotalTimeMs.toDouble() / currentTrackedCount) / 1000.0
        _averageResponseTime.value = String.format(Locale.US, "%.1fs", avgSec)
    }

    fun cancelGeminiRequest() {
        val currentJob = geminiJob
        if (currentJob != null && currentJob.isActive) {
            currentJob.cancel()
            geminiJob = null
        }
        timerJob?.cancel()
        timerJob = null
        _elapsedTimeSeconds.value = 0L

        val currentState = _uiState.value
        if (currentState is UiState.Success && currentState.geminiAnswer == null) {
            _uiState.value = UiState.Error("Request cancelled by user", currentState.result)
        }
    }

    fun onImageSelected(uri: Uri?) {
        _imageUri.value = uri
        if (uri != null) {
            Log.d("MainViewModel", "Image selected/captured: $uri at timestamp: ${System.currentTimeMillis()}")
            processImage(uri)
            scheduleImageUpload(uri)
        }
    }

    private fun scheduleImageUpload(uri: Uri) {
        try {
            val uploadWorkRequest = OneTimeWorkRequestBuilder<ImageUploadWorker>()
                .setInputData(workDataOf(ImageUploadWorker.KEY_IMAGE_URI to uri.toString()))
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()

            WorkManager.getInstance(getApplication())
                .enqueue(uploadWorkRequest)

            Log.d("MainViewModel", "Enqueued background upload work request for $uri")
        } catch (e: Exception) {
            Log.e("MainViewModel", "WorkManager enqueue failed: ${e.message}")
        }
    }

    private fun processImage(uri: Uri) {
        viewModelScope.launch {
            _uiState.value = UiState.Loading
            val ocrResult = textRecognitionService.extractQuestionAndOptions(uri)
            ocrResult.onSuccess { result ->
                _uiState.value = UiState.Success(result, null)
                fetchGeminiAnswer(result)
            }.onFailure { error ->
                _uiState.value = UiState.Error(error.message ?: "OCR error")
            }
        }
    }

    fun retry() {
        val currentState = _uiState.value
        if (currentState is UiState.Error) {
            val result = currentState.result
            if (result != null) {
                _uiState.value = UiState.Success(result, null)
                fetchGeminiAnswer(result)
            } else {
                _imageUri.value?.let { processImage(it) }
            }
        } else if (currentState is UiState.Success) {
            val result = currentState.result
            _uiState.value = UiState.Success(result, null)
            fetchGeminiAnswer(result)
        }
    }

    fun retryWithResultForTesting(result: OcrResult) {
        _uiState.value = UiState.Success(result, null)
        fetchGeminiAnswer(result)
    }

    private fun fetchGeminiAnswer(result: OcrResult) {
        geminiJob?.cancel()
        timerJob?.cancel()

        val startTimeMs = System.currentTimeMillis()
        _elapsedTimeSeconds.value = 0L

        timerJob = viewModelScope.launch {
            while (isActive) {
                _elapsedTimeSeconds.value = (System.currentTimeMillis() - startTimeMs) / 1000
                delay(100)
            }
        }

        geminiJob = viewModelScope.launch {
            try {
                val geminiResult = withTimeout(30_000L) {
                    activeGeminiService.getAnswer(result.question, result.options)
                }
                val durationMs = System.currentTimeMillis() - startTimeMs
                timerJob?.cancel()

                geminiResult.onSuccess { answer ->
                    recordResponseTime(durationMs)
                    _uiState.value = UiState.Success(result, answer)
                    incrementAnswerCount()
                }.onFailure { error ->
                    _uiState.value = UiState.Error(error.message ?: "Gemini error", result)
                }
            } catch (e: TimeoutCancellationException) {
                timerJob?.cancel()
                _uiState.value = UiState.Error("Request timed out", result)
            } catch (e: CancellationException) {
                timerJob?.cancel()
                _uiState.value = UiState.Error("Request cancelled by user", result)
            } finally {
                timerJob?.cancel()
            }
        }
    }

    sealed class UiState {
        object Idle : UiState()
        object Loading : UiState()
        data class Success(val result: OcrResult, val geminiAnswer: String?) : UiState()
        data class Error(val message: String, val result: OcrResult? = null) : UiState()
    }
}
