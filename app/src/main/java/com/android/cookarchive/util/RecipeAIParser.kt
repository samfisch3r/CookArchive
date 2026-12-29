package com.android.cookarchive.util

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import androidx.core.graphics.scale
import com.android.cookarchive.BuildConfig
import com.android.cookarchive.data.entities.Ingredient
import com.android.cookarchive.data.entities.InstructionStep
import com.android.cookarchive.data.entities.Recipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.milliseconds

object RecipeAIParser {

    private const val TAG = "RecipeAIParser"
    private const val GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"

    var lastFailureReason: String? = null
        private set

    // Active Gemini Developer API multimodal models (newest / most capable fast models first)
    private val MODEL_CANDIDATES = listOf(
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
        "gemini-2.5-flash-lite"
    )

    private class GeminiApiException(val statusCode: Int, message: String) : IOException(message)

    private fun isQuotaError(e: Exception): Boolean {
        if (e is GeminiApiException && e.statusCode == 429) return true
        val msg = e.message ?: ""
        return msg.contains("QuotaExceededException", ignoreCase = true) ||
            msg.contains("Quota exceeded", ignoreCase = true) ||
            msg.contains("limit: 20", ignoreCase = true) ||
            msg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
            msg.contains("429", ignoreCase = true)
    }

    private fun isNonRetryableApiError(e: Exception): Boolean {
        if (e is GeminiApiException && e.statusCode in listOf(400, 401, 403, 404, 429)) {
            return true
        }
        val msg = e.message ?: ""
        return msg.contains("404") || msg.contains("NOT_FOUND") || isQuotaError(e)
    }

    private fun formatError(e: Exception): String {
        val msg = e.message ?: ""
        return when {
            isQuotaError(e) ->
                "Gemini AI rate limit reached (Quota Exceeded). Please wait ~1 minute or upgrade quota."

            (e is GeminiApiException && (e.statusCode == 401 || e.statusCode == 403)) ||
                msg.contains("API_KEY_INVALID", ignoreCase = true) ||
                msg.contains("API key", ignoreCase = true) ->
                "Gemini API key is invalid or not configured."

            (e is GeminiApiException && e.statusCode == 404) ||
                msg.contains("NOT_FOUND", ignoreCase = true) ||
                msg.contains("404", ignoreCase = true) ->
                "Selected Gemini model is not supported for this API key."

            e is UnknownHostException || e is SocketTimeoutException || e is IOException ->
                "Network connection failed during AI scan."

            else -> "AI error: ${e.localizedMessage ?: msg}"
        }
    }

    private suspend fun <T> retryWithBackoff(
        maxAttempts: Int = 3,
        initialDelayMs: Long = 500L,
        factor: Double = 2.0,
        block: suspend () -> T
    ): T {
        var currentDelay = initialDelayMs
        repeat(maxAttempts - 1) { attempt ->
            try {
                return block()
            } catch (e: Exception) {
                if (isNonRetryableApiError(e)) {
                    throw e
                }
                Log.w(TAG, "Attempt ${attempt + 1} failed (${e.javaClass.simpleName}: ${e.message}). Retrying in ${currentDelay}ms...")
                delay(currentDelay.milliseconds)
                currentDelay = (currentDelay * factor).toLong()
            }
        }
        return block()
    }

    data class AIParseResult(
        val scrapedRecipe: RecipeScraper.ScrapedRecipe,
        val foodImageIndex: Int? = null
    )

    private fun String.cleanSpaces(): String =
        this.replace("ß", "ss")
            .replace("ẞ", "SS")
            .replace("\u00A0", " ")
            .replace("\\s+".toRegex(), " ")
            .trim()

    private fun scaleBitmapForAI(original: Bitmap, maxDimension: Int = 1600): Bitmap {
        val width = original.width
        val height = original.height
        if (width <= maxDimension && height <= maxDimension) return original
        val ratio = minOf(maxDimension.toFloat() / width, maxDimension.toFloat() / height)
        val targetW = (width * ratio).toInt().coerceAtLeast(1)
        val targetH = (height * ratio).toInt().coerceAtLeast(1)
        return original.scale(targetW, targetH)
    }

    private fun encodeBitmapToBase64Jpeg(bitmap: Bitmap): String {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private suspend fun generateJsonContent(
        modelName: String,
        parts: JSONArray
    ): String? = withContext(Dispatchers.IO) {
        val requestBody = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", parts)
                )
            )
            put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json")
            )
        }

        val url = URL("$GEMINI_API_BASE/$modelName:generateContent")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("x-goog-api-key", BuildConfig.GEMINI_API_KEY)
            connectTimeout = 20000
            readTimeout = 60000
        }

        try {
            connection.outputStream.use { out ->
                out.write(requestBody.toString().toByteArray(Charsets.UTF_8))
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                throw GeminiApiException(code, "HTTP $code: $responseText")
            }

            val root = JSONObject(responseText)
            val candidates = root.optJSONArray("candidates") ?: return@withContext null
            if (candidates.length() == 0) return@withContext null

            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return@withContext null
            val responseParts = content.optJSONArray("parts") ?: return@withContext null

            val textBuilder = StringBuilder()
            for (i in 0 until responseParts.length()) {
                val part = responseParts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val partText = part.optString("text", "")
                if (partText.isNotEmpty()) {
                    textBuilder.append(partText)
                }
            }
            textBuilder.toString().trim().ifBlank { null }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun parseFromImages(bitmaps: List<Bitmap>): AIParseResult? {
        if (bitmaps.isEmpty()) return null
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            lastFailureReason = "Gemini API key is invalid or not configured."
            return null
        }

        lastFailureReason = null
        val encodedImages = withContext(Dispatchers.Default) {
            bitmaps.map { encodeBitmapToBase64Jpeg(scaleBitmapForAI(it)) }
        }

        val promptText = """
            Analyze these images of a recipe or cookbook pages. I am providing ${encodedImages.size} images.
            Extract all information and return a raw JSON object with the following format.
            Retain the exact original language of the text as found in the source documents.
            Ensure all text uses clean, single spacing between words and sentences without double spaces.
            For unit, if there is no specific unit (e.g. items, pieces, or count), use an empty string "" instead of null or "null".

            Identify which image (by 0-based index) is the best photo of the finished dish/food.

            JSON template:
            {
              "title": "Recipe Title",
              "description": "Short summary",
              "category": "Category",
              "defaultServings": 4,
              "foodImageIndex": 0,
              "ingredients": [
                { "name": "Ingredient name", "quantity": 250.0, "unit": "g" }
              ],
              "steps": [
                "Instruction step text 1",
                "Instruction step text 2"
              ]
            }
            Return ONLY the raw JSON content, no markdown blocks.
        """.trimIndent()

        val parts = JSONArray().apply {
            encodedImages.forEach { base64 ->
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", base64)
                    )
                )
            }
            put(JSONObject().put("text", promptText))
        }

        var lastException: Exception? = null
        for (modelName in MODEL_CANDIDATES) {
            try {
                val jsonText = retryWithBackoff {
                    generateJsonContent(modelName, parts)
                } ?: continue

                val result = parseJsonToResult(jsonText)
                if (result != null) {
                    Log.d(TAG, "Successfully parsed images using model: $modelName")
                    lastFailureReason = null
                    return result
                }
            } catch (e: Exception) {
                lastException = e
                if (lastFailureReason == null || isQuotaError(e)) {
                    lastFailureReason = formatError(e)
                }
                Log.w(TAG, "Model $modelName failed for image parsing: ${e.message}")
                if (e is GeminiApiException && (e.statusCode == 401 || e.statusCode == 403)) {
                    break
                }
            }
        }

        if (lastException != null && lastFailureReason == null) {
            lastFailureReason = formatError(lastException)
        }
        return null
    }

    suspend fun parseFromWebText(text: String): RecipeScraper.ScrapedRecipe? {
        if (text.isBlank()) return null
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            lastFailureReason = "Gemini API key is invalid or not configured."
            return null
        }

        lastFailureReason = null

        val promptText = """
            Analyze the following text extracted from a recipe website.
            Extract all recipe information and return a raw JSON object with the following format.
            Retain the exact original language of the text.
            Ensure all text uses clean, single spacing between words and sentences without double spaces or HTML tags.
            For unit, if there is no specific unit (e.g. items, pieces, or count), use an empty string "" instead of null or "null".

            JSON template:
            {
              "title": "Recipe Title",
              "description": "Short summary",
              "category": "Category",
              "defaultServings": 4,
              "ingredients": [
                { "name": "Ingredient name", "quantity": 250.0, "unit": "g" }
              ],
              "steps": [
                "Instruction step text 1",
                "Instruction step text 2"
              ]
            }
            Return ONLY the raw JSON content, no markdown blocks.

            Website Text:
            $text
        """.trimIndent()

        val parts = JSONArray().put(JSONObject().put("text", promptText))

        var lastException: Exception? = null
        for (modelName in MODEL_CANDIDATES) {
            try {
                val jsonText = retryWithBackoff {
                    generateJsonContent(modelName, parts)
                } ?: continue

                val result = parseJsonToResult(jsonText)
                if (result?.scrapedRecipe != null) {
                    Log.d(TAG, "Successfully parsed web text using model: $modelName")
                    lastFailureReason = null
                    return result.scrapedRecipe
                }
            } catch (e: Exception) {
                lastException = e
                if (lastFailureReason == null || isQuotaError(e)) {
                    lastFailureReason = formatError(e)
                }
                Log.w(TAG, "Model $modelName failed for web text parsing: ${e.message}")
                if (e is GeminiApiException && (e.statusCode == 401 || e.statusCode == 403)) {
                    break
                }
            }
        }

        if (lastException != null && lastFailureReason == null) {
            lastFailureReason = formatError(lastException)
        }
        return null
    }

    private fun parseJsonToResult(jsonText: String): AIParseResult? {
        return try {
            val startIndex = jsonText.indexOf('{')
            val endIndex = jsonText.lastIndexOf('}')
            if (startIndex == -1 || endIndex == -1 || startIndex >= endIndex) {
                Log.e(TAG, "No valid JSON object bounds found in response: $jsonText")
                return null
            }

            val cleanJson = jsonText.substring(startIndex, endIndex + 1).trim()
            val json = JSONObject(cleanJson)

            val title = json.optString("title", "AI Imported Recipe").cleanSpaces()
            val description = json.optString("description", "").cleanSpaces()
            val category = json.optString("category", "General").cleanSpaces()
            val servings = json.optInt("defaultServings", 4)
            val foodImageIndex = if (json.has("foodImageIndex") && !json.isNull("foodImageIndex")) json.getInt("foodImageIndex") else null

            val recipe = Recipe(
                title = title,
                description = description,
                category = category,
                defaultServings = servings,
                imagePath = null
            )

            val ingredientsList = mutableListOf<Ingredient>()
            val jsonIngredients = json.optJSONArray("ingredients")
            if (jsonIngredients != null) {
                for (i in 0 until jsonIngredients.length()) {
                    val item = jsonIngredients.optJSONObject(i) ?: continue

                    val rawName = if (item.isNull("name")) "" else item.optString("name", "").cleanSpaces()
                    val cleanName = if (rawName.equals("null", ignoreCase = true)) "" else rawName

                    val rawUnit = if (item.isNull("unit")) "" else item.optString("unit", "").cleanSpaces()
                    val cleanUnit = if (
                        rawUnit.equals("null", ignoreCase = true) ||
                        rawUnit.equals("none", ignoreCase = true) ||
                        rawUnit.equals("n/a", ignoreCase = true)
                    ) "" else rawUnit

                    ingredientsList.add(
                        Ingredient(
                            recipeId = 0,
                            name = cleanName,
                            quantity = item.optDouble("quantity", 0.0),
                            unit = cleanUnit
                        )
                    )
                }
            }

            val stepsList = mutableListOf<InstructionStep>()
            val jsonSteps = json.optJSONArray("steps")
            if (jsonSteps != null) {
                for (i in 0 until jsonSteps.length()) {
                    val rawStepText = jsonSteps.optString(i, "").cleanSpaces()
                    if (rawStepText.isNotBlank()) {
                        stepsList.add(
                            InstructionStep(
                                recipeId = 0,
                                stepNumber = stepsList.size + 1,
                                instructionText = rawStepText
                            )
                        )
                    }
                }
            }

            AIParseResult(
                scrapedRecipe = RecipeScraper.ScrapedRecipe(recipe, ingredientsList, stepsList),
                foodImageIndex = foodImageIndex
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing JSON to result. Text was: $jsonText", e)
            null
        }
    }
}
