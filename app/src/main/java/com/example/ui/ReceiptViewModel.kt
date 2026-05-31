package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AppDatabase
import com.example.data.GeminiService
import com.example.data.Receipt
import com.example.data.ReceiptRepository
import com.example.data.VerificationEngine
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.InputStream

class ReceiptViewModel(application: Application) : AndroidViewModel(application) {

    private val repository: ReceiptRepository
    val allReceipts: StateFlow<List<Receipt>>

    private val _activeReceipt = MutableStateFlow<Receipt?>(null)
    val activeReceipt: StateFlow<Receipt?> = _activeReceipt.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    private val _onlineStatusMsg = MutableStateFlow<String?>(null)
    val onlineStatusMsg: StateFlow<String?> = _onlineStatusMsg.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    init {
        val database = AppDatabase.getDatabase(application)
        repository = ReceiptRepository(database.receiptDao())
        
        allReceipts = repository.allReceipts
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )
    }

    /**
     * Resets any ongoing processing errors or active selected receipts.
     */
    fun clearActiveReceipt() {
        _activeReceipt.value = null
        _onlineStatusMsg.value = null
        _errorMessage.value = null
    }

    /**
     * Scans a text input (SMS or manually pasted transaction text) and runs local matching + online bank handshake.
     */
    fun processRawText(rawText: String) {
        if (rawText.isBlank()) {
            _errorMessage.value = "Content cannot be empty. Please scan or enter transaction details."
            return
        }

        viewModelScope.launch {
            _isProcessing.value = true
            _errorMessage.value = null
            _onlineStatusMsg.value = "Analyzing transaction string..."

            try {
                // Determine whether Gemini is configured. If so, attempt online AI verification first!
                var parsedReceipt = GeminiService.verifyReceiptOnline(rawText, null)

                if (parsedReceipt == null) {
                    // Fall back to robust regex matching
                    _onlineStatusMsg.value = "Performing secure regex parsing..."
                    parsedReceipt = VerificationEngine.parseLocalReceipt(rawText)
                }

                _activeReceipt.value = parsedReceipt

                // Perform the Simulated Online Register Check
                if (parsedReceipt.isLegit) {
                    _onlineStatusMsg.value = "Dialing central monetary clearing endpoint..."
                    val checkResult = VerificationEngine.verifyTransactionIDOnline(
                        parsedReceipt.transactionId,
                        parsedReceipt.amount
                    )

                    if (checkResult.isValid) {
                        _onlineStatusMsg.value = checkResult.syncMessage
                        // Update receipt verification context
                        val verifiedReceipt = parsedReceipt.copy(
                            verificationStatus = "VERIFIED",
                            isLegit = true,
                            securityRemarks = parsedReceipt.securityRemarks + "\n" + checkResult.syncMessage
                        )
                        _activeReceipt.value = verifiedReceipt
                        // Automatically persist verified transfers to the Room database!
                        saveReceipt(verifiedReceipt)
                    } else {
                        _onlineStatusMsg.value = checkResult.syncMessage
                        val failedReceipt = parsedReceipt.copy(
                            verificationStatus = "REJECTED",
                            isLegit = false,
                            securityRemarks = parsedReceipt.securityRemarks + "\n" + checkResult.syncMessage
                        )
                        _activeReceipt.value = failedReceipt
                        saveReceipt(failedReceipt)
                    }
                } else {
                    _onlineStatusMsg.value = "Local Auditing Risk Flagged!"
                    saveReceipt(parsedReceipt)
                }

            } catch (e: Exception) {
                Log.e("ReceiptViewModel", "Error processing text: ${e.message}", e)
                _errorMessage.value = "Verification error: ${e.localizedMessage}"
            } finally {
                _isProcessing.value = false
            }
        }
    }

    /**
     * Decodes and validates a visual QR photo / receipt upload from the gallery.
     */
    fun processImageUri(uri: Uri) {
        viewModelScope.launch {
            _isProcessing.value = true
            _errorMessage.value = null
            _onlineStatusMsg.value = "Decompressing digital receipt..."

            val context = getApplication<Application>().applicationContext
            try {
                val inputStream: InputStream? = context.contentResolver.openInputStream(uri)
                val bitmap = BitmapFactory.decodeStream(inputStream)

                if (bitmap == null) {
                    _errorMessage.value = "Failed to load receipt image file."
                    _isProcessing.value = false
                    return@launch
                }

                _onlineStatusMsg.value = "Scanning for QR barcodes..."
                val inputImage = InputImage.fromBitmap(bitmap, 0)
                val scanner = BarcodeScanning.getClient()

                try {
                    val barcodes = kotlinx.coroutines.tasks.await(scanner.process(inputImage))
                    if (barcodes.isNotEmpty()) {
                        val qrContent = barcodes[0].rawValue ?: ""
                        _onlineStatusMsg.value = "QR Code parsed. Starting deep online verify..."
                        processRawText(qrContent)
                    } else {
                        _onlineStatusMsg.value = "No QR barcode found. Querying Gemini Vision OCR..."
                        processImageViaGeminiVision(bitmap)
                    }
                } catch (e: Exception) {
                    _onlineStatusMsg.value = "Optical reader failed. Invoking Gemini Vision scanner..."
                    processImageViaGeminiVision(bitmap)
                }

            } catch (e: Exception) {
                Log.e("ReceiptViewModel", "Error loading image: ${e.message}", e)
                _errorMessage.value = "Image loader failure: ${e.localizedMessage}"
            } finally {
                _isProcessing.value = false
            }
        }
    }

    /**
     * Query Gemini Vision with the receipt image bitmap directly if barcodes are missing.
     * Must be called from within an existing coroutine scope that manages _isProcessing.
     */
    private suspend fun processImageViaGeminiVision(bitmap: Bitmap) {
        try {
            val parsedReceipt = GeminiService.verifyReceiptOnline(
                rawText = "Visual scan of photo/screenshot.",
                bitmap = bitmap
            )

            if (parsedReceipt != null) {
                _activeReceipt.value = parsedReceipt
                _onlineStatusMsg.value = "Gemini parsed and audited receipt successfully."

                if (parsedReceipt.isLegit) {
                    _onlineStatusMsg.value = "Querying live settlement status..."
                    val checkResult = VerificationEngine.verifyTransactionIDOnline(
                        parsedReceipt.transactionId,
                        parsedReceipt.amount
                    )
                    val verifiedReceipt = parsedReceipt.copy(
                        verificationStatus = if (checkResult.isValid) "VERIFIED" else "REJECTED",
                        isLegit = checkResult.isValid,
                        securityRemarks = parsedReceipt.securityRemarks + "\n" + checkResult.syncMessage
                    )
                    _activeReceipt.value = verifiedReceipt
                    saveReceipt(verifiedReceipt)
                    _onlineStatusMsg.value = checkResult.syncMessage
                } else {
                    saveReceipt(parsedReceipt)
                    _onlineStatusMsg.value = "Audited risk flagged by Gemini Vision!"
                }
            } else {
                _errorMessage.value = "Failed to extract transaction fields. Please verify the photo is a distinct CBE/Telebirr receipt, or copy-paste the transaction details instead."
            }
        } catch (e: Exception) {
            Log.e("ReceiptViewModel", "Error in Gemini Vision processor: ${e.message}", e)
            _errorMessage.value = "Astraea Engine failure: ${e.localizedMessage}. Please try copying receipt SMS details instead."
        }
    }

    private fun saveReceipt(receipt: Receipt) {
        viewModelScope.launch {
            repository.insert(receipt)
        }
    }

    fun deleteReceipt(id: Int) {
        viewModelScope.launch {
            repository.deleteById(id)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            repository.clearAll()
        }
    }
}
