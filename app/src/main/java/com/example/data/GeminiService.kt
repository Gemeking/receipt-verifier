package com.example.data

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.http.Query
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.json.JSONObject

// --- Gemini Request/Response Models ---

@JsonClass(generateAdapter = true)
data class GeminiPart(
    @Json(name = "text") val text: String? = null,
    @Json(name = "inlineData") val inlineData: GeminiInlineData? = null
)

@JsonClass(generateAdapter = true)
data class GeminiInlineData(
    @Json(name = "mimeType") val mimeType: String,
    @Json(name = "data") val data: String
)

@JsonClass(generateAdapter = true)
data class GeminiContent(
    @Json(name = "parts") val parts: List<GeminiPart>
)

@JsonClass(generateAdapter = true)
data class ResponseFormatText(
    @Json(name = "mimeType") val mimeType: String
)

@JsonClass(generateAdapter = true)
data class ResponseFormat(
    @Json(name = "type") val type: String? = null,
    @Json(name = "text") val text: ResponseFormatText? = null
)

@JsonClass(generateAdapter = true)
data class GeminiGenerationConfig(
    @Json(name = "responseMimeType") val responseMimeType: String? = null,
    @Json(name = "temperature") val temperature: Float? = null
)

@JsonClass(generateAdapter = true)
data class GeminiRequest(
    @Json(name = "contents") val contents: List<GeminiContent>,
    @Json(name = "generationConfig") val generationConfig: GeminiGenerationConfig? = null,
    @Json(name = "systemInstruction") val systemInstruction: GeminiContent? = null
)

// --- Retrofit API Service ---

interface GeminiApi {
    @POST("v1beta/models/gemini-2.0-flash:generateContent")
    suspend fun generateContent(
        @Query("key") apiKey: String,
        @Body request: GeminiRequest
    ): ResponseBody
}

object GeminiClient {
    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val retrofit = Retrofit.Builder()
        .baseUrl("https://generativelanguage.googleapis.com/")
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()

    val api: GeminiApi = retrofit.create(GeminiApi::class.java)
}

// --- High Level API Wrapper ---

object GeminiService {
    private const val TAG = "GeminiService"

    /**
     * Parse and verify a transaction draft, image, or raw QR payload via Gemini.
     */
    suspend fun verifyReceiptOnline(
        rawText: String?,
        bitmap: Bitmap?
    ): Receipt? = withContext(Dispatchers.IO) {
        val apiKey = BuildConfig.GEMINI_API_KEY

        if (apiKey.isEmpty() || apiKey == "MY_GEMINI_API_KEY" || apiKey == "GEMINI_API_KEY") {
            Log.w(TAG, "Gemini API key is not configured, skipping online AI analysis.")
            return@withContext null
        }

        try {
            val parts = mutableListOf<GeminiPart>()

            if (rawText != null) {
                parts.add(GeminiPart(text = "Raw Content scanned or pasted:\n$rawText"))
            }

            if (bitmap != null) {
                val base64Image = bitmapToBase64(bitmap)
                parts.add(GeminiPart(inlineData = GeminiInlineData(mimeType = "image/jpeg", data = base64Image)))
                parts.add(GeminiPart(text = "Please examine this Ethiopian bank receipt / e-receipt screenshot or image scan."))
            }

            if (parts.isEmpty()) return@withContext null

            // We instruct Gemini to analyze and verify the receipt and return structured JSON
            val systemInstruction = GeminiContent(
                parts = listOf(
                    GeminiPart(
                        text = """
                        You are an expert financial receipt examiner for Ethiopian banks, focusing on Commercial Bank of Ethiopia (CBE, CBE Birr) and Telebirr (Ethio Telecom).
                        Your task is to parse receipt text or receipt images securely, detect if it's CBE or Telebirr, and extract core fields.
                        
                        You MUST return a clean JSON object containing EXACTLY this structure and nothing else. Output MUST be ONLY valid JSON:
                        {
                          "provider": "CBE" or "Telebirr",
                          "transactionId": "string transaction reference, eg. FT23412 or RefID",
                          "senderName": "Sender Name (Who sent it)",
                          "recipientName": "Recipient Name (To whom)",
                          "amount": 1000.0, (Double value of the money transferred, without commas or characters),
                          "currency": "ETB",
                          "date": "Date of transaction, format: YYYY-MM-DD HH:MM",
                          "isLegit": true or false,
                          "verificationStatus": "VERIFIED" or "SUSPICIOUS" or "REJECTED",
                          "securityRemarks": "A short, helpful remark about verification. E.g. Verified with bank standard receipt layout and checksum matching."
                        }
                        
                        Rules:
                        1. If the receipt has suspicious indicators (e.g. invalid date, amount mismatch, photoshopped-looking text artifacts if analyzing image, unusual reference format), set isLegit to false, verificationStatus to 'SUSPICIOUS' or 'REJECTED' and explain in securityRemarks.
                        2. If any field is missing, search carefully: 
                           - CBE receipts usually show "Your wallet transfer of ...", "FT...", "Sender Mobile ...", "Beneficiary ...".
                           - Telebirr receipts say "Trans ID: ...", "Transaction No: ...", "Payer Name: ...", "Payee Name: ...", "Amount: ...".
                        3. Ensure the amount is extracted as a raw double (e.g., 2000.50).
                        """.trimIndent()
                    )
                )
            )

            val request = GeminiRequest(
                contents = listOf(GeminiContent(parts = parts)),
                generationConfig = GeminiGenerationConfig(
                    responseMimeType = "application/json",
                    temperature = 0.1f
                ),
                systemInstruction = systemInstruction
            )

            val responseBody = GeminiClient.api.generateContent(apiKey, request)
            val jsonString = responseBody.string()
            Log.d(TAG, "Gemini Response: $jsonString")

            val jsonObject = JSONObject(jsonString)
            // Extract the result text from candidates -> content -> parts -> text
            val candidates = jsonObject.getJSONArray("candidates")
            val partText = candidates.getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")

            Log.d(TAG, "Extracted Part Text: $partText")

            val parsedJson = JSONObject(partText.trim())
            val provider = parsedJson.optString("provider", "CBE")
            val transactionId = parsedJson.optString("transactionId", "UNKNOWN")
            val senderName = parsedJson.optString("senderName", "Unknown Sender")
            val recipientName = parsedJson.optString("recipientName", "Unknown Recipient")
            val amount = parsedJson.optDouble("amount", 0.0)
            val currency = parsedJson.optString("currency", "ETB")
            val date = parsedJson.optString("date", "Unknown Date")
            val isLegit = parsedJson.optBoolean("isLegit", true)
            val verificationStatus = parsedJson.optString("verificationStatus", "VERIFIED")
            val securityRemarks = parsedJson.optString("securityRemarks", "Scanned & Verified")

            Receipt(
                transactionId = transactionId,
                provider = provider,
                senderName = senderName,
                recipientName = recipientName,
                amount = amount,
                currency = currency,
                date = date,
                verificationStatus = verificationStatus,
                securityRemarks = securityRemarks,
                isLegit = isLegit,
                rawContent = rawText ?: "Scanned from image"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error calling Gemini: ${e.message}", e)
            null
        }
    }

    private fun bitmapToBase64(bitmap: Bitmap): String {
        val outputStream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, outputStream)
        return Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
    }
}
