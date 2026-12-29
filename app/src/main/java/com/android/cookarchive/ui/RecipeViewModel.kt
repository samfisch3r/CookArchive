package com.android.cookarchive.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.android.cookarchive.data.RecipeDatabase
import com.android.cookarchive.data.entities.Ingredient
import com.android.cookarchive.data.entities.InstructionStep
import com.android.cookarchive.data.entities.MealHistoryItem
import com.android.cookarchive.data.entities.MealPlan
import com.android.cookarchive.data.entities.Recipe
import com.android.cookarchive.data.entities.RecipeRating
import com.android.cookarchive.data.entities.RecipeWithDetails
import com.android.cookarchive.data.entities.ShoppingListItem
import com.android.cookarchive.ui.screens.getNext5Days
import com.android.cookarchive.util.BackupUtil
import com.android.cookarchive.util.ImageStorage
import com.android.cookarchive.util.RecipeAIParser
import com.android.cookarchive.util.RecipeScraper
import com.android.cookarchive.util.WebSyncUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class RecipeViewModel(application: Application) : AndroidViewModel(application) {

    private val db = RecipeDatabase.getDatabase(application)
    private val dao = db.recipeDao()

    val allRecipes = dao.getAllRecipes()
    val allMealPlans = dao.getAllMealPlans()
    val allShoppingItems = dao.getAllShoppingItems()
    val allRatings = dao.getAllRatings()

    private val _currentRecipe = MutableStateFlow<RecipeWithDetails?>(null)
    val currentRecipe: StateFlow<RecipeWithDetails?> = _currentRecipe.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _recipeWishes = MutableStateFlow<List<WebSyncUtil.MealWish>>(emptyList())
    val recipeWishes: StateFlow<List<WebSyncUtil.MealWish>> = _recipeWishes.asStateFlow()

    private val _errorEvents = MutableSharedFlow<String>()
    val errorEvents: SharedFlow<String> = _errorEvents.asSharedFlow()

    private var loadRecipeJob: Job? = null
    private var isWishesLoaded = false

    init {
        processPastMealPlans()
        fetchRecipeWishes()
    }

    fun fetchRecipeWishes() {
        viewModelScope.launch {
            val wishes = withContext(Dispatchers.IO) {
                WebSyncUtil.fetchWishesFromWeb()
            }
            _recipeWishes.value = wishes
            isWishesLoaded = true
        }
    }

    fun refreshMenuPlan() {
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                withContext(Dispatchers.IO) {
                    processPastMealPlansInternal()
                    val remoteData = WebSyncUtil.fetchDataFromWeb()
                    _recipeWishes.value = remoteData.wishes
                    isWishesLoaded = true

                    if (remoteData.ratings.isNotEmpty()) {
                        val roomRatings = remoteData.ratings.map { r ->
                            RecipeRating(
                                id = r.id,
                                recipeId = r.recipeId,
                                title = r.title,
                                rating = r.rating,
                                date = r.date,
                                comment = r.comment,
                                timestamp = r.timestamp
                            )
                        }
                        dao.insertRatings(roomRatings)
                    }
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun dismissWish(wishId: String) {
        viewModelScope.launch {
            val updatedWishes = _recipeWishes.value.filter { it.id != wishId }
            _recipeWishes.value = updatedWishes
            syncMealPlanToWeb()
        }
    }

    private fun processPastMealPlans() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                processPastMealPlansInternal()
                syncMealPlanToWeb()
            }
        }
    }

    private suspend fun processPastMealPlansInternal() {
        val todayIso = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        val recipesList = dao.getAllRecipesListSync()
        val titleToRecipeMap = recipesList.associateBy { it.recipe.title.trim().lowercase() }
        
        db.withTransaction {
            val pastPlans = dao.getPastMealPlansSync(todayIso)
            if (pastPlans.isNotEmpty()) {
                pastPlans.forEach { pastPlan ->
                    try {
                        val resolvedRecipeId = pastPlan.mealPlan.recipeId
                            ?: titleToRecipeMap[pastPlan.displayTitle.trim().lowercase()]?.recipe?.id

                        val pastDate = LocalDate.parse(pastPlan.mealPlan.date, DateTimeFormatter.ISO_LOCAL_DATE)
                        val lastCookedMs = pastDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

                        if (resolvedRecipeId != null) {
                            dao.updateRecipeCookStats(resolvedRecipeId, lastCookedMs)
                        }

                        dao.insertMealHistory(
                            MealHistoryItem(
                                recipeId = resolvedRecipeId,
                                title = pastPlan.displayTitle,
                                date = pastPlan.mealPlan.date
                            )
                        )

                        dao.deleteMealPlan(pastPlan.mealPlan)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
                dao.trimMealHistory()
            }
        }
    }

    fun loadRecipe(id: Long) {
        loadRecipeJob?.cancel()
        loadRecipeJob = viewModelScope.launch {
            dao.getRecipeById(id).collect { recipe ->
                _currentRecipe.value = recipe
            }
        }
    }

    fun scrapeAndSaveRecipe(url: String) {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val normalizedUrl = RecipeScraper.normalizeUrl(url)

                val fetchResult = withContext(Dispatchers.IO) {
                    RecipeScraper.fetchAndScrape(normalizedUrl)
                }

                var scraped = fetchResult?.scrapedRecipe

                if (scraped == null || (scraped.ingredients.isEmpty() && scraped.steps.isEmpty())) {
                    val webpageData = fetchResult?.webpageData
                    if (webpageData != null && webpageData.text.isNotBlank()) {
                        val aiScraped = withContext(Dispatchers.IO) {
                            RecipeAIParser.parseFromWebText(webpageData.text)
                        }
                        if (aiScraped != null) {
                            scraped = aiScraped
                            if (scraped.recipe.imagePath.isNullOrBlank() && !webpageData.mainImageUrl.isNullOrBlank()) {
                                scraped = scraped.copy(recipe = scraped.recipe.copy(imagePath = webpageData.mainImageUrl))
                            }
                        }
                    }
                }

                if (scraped != null && (scraped.ingredients.isNotEmpty() || scraped.steps.isNotEmpty())) {
                    var finalRecipe = scraped.recipe
                    
                    val imageUrl = finalRecipe.imagePath
                    if (!imageUrl.isNullOrBlank()) {
                        val localPath = withContext(Dispatchers.IO) {
                            ImageStorage.saveImageFromUrl(getApplication(), imageUrl)
                        }
                        if (localPath != null) {
                            finalRecipe = finalRecipe.copy(imagePath = localPath)
                        }
                    }
                    
                    withContext(Dispatchers.IO) {
                        db.withTransaction {
                            val recipeId = dao.insertRecipe(finalRecipe)
                            dao.insertIngredients(scraped.ingredients.map { it.copy(recipeId = recipeId) })
                            dao.insertSteps(scraped.steps.map { it.copy(recipeId = recipeId) })
                        }
                    }
                } else {
                    val reason = RecipeAIParser.lastFailureReason
                    val errorText = if (!reason.isNullOrBlank()) {
                        "Could not parse recipe: $reason"
                    } else {
                        "Could not parse recipe from URL. No structured data found and AI fallback failed."
                    }
                    _errorEvents.emit(errorText)
                }
            } catch (e: Exception) {
                _errorEvents.emit("Failed to import recipe: ${e.message}")
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun importRecipeFromImages(bitmaps: List<Bitmap>) {
        if (bitmaps.isEmpty()) return
        
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val result = withContext(Dispatchers.IO) {
                    RecipeAIParser.parseFromImages(bitmaps)
                }
                
                if (result != null) {
                    val scraped = result.scrapedRecipe
                    
                    val heroIndex = result.foodImageIndex?.coerceIn(0, bitmaps.size - 1) ?: 0
                    val heroBitmap = bitmaps[heroIndex]
                    val localImagePath = ImageStorage.saveBitmap(getApplication(), heroBitmap)
                    
                    val finalRecipe = scraped.recipe.copy(imagePath = localImagePath)

                    withContext(Dispatchers.IO) {
                        db.withTransaction {
                            val recipeId = dao.insertRecipe(finalRecipe)
                            dao.insertIngredients(scraped.ingredients.map { it.copy(recipeId = recipeId) })
                            dao.insertSteps(scraped.steps.map { it.copy(recipeId = recipeId) })
                        }
                    }
                } else {
                    val reason = RecipeAIParser.lastFailureReason
                    val errorText = if (!reason.isNullOrBlank()) {
                        "AI Scan failed: $reason"
                    } else {
                        "AI Scan failed. Please check your API key and image clarity."
                    }
                    _errorEvents.emit(errorText)
                }
            } catch (e: Exception) {
                _errorEvents.emit("AI Import error: ${e.message}")
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun updateRecipe(recipe: Recipe, ingredients: List<Ingredient>, steps: List<InstructionStep>) {
        viewModelScope.launch {
            val savedRecipeId = withContext(Dispatchers.IO) {
                val oldDetails = if (recipe.id != 0L) dao.getRecipeById(recipe.id).firstOrNull() else null
                val oldImagePaths = buildSet {
                    oldDetails?.recipe?.imagePath?.let { add(it) }
                    oldDetails?.steps?.mapNotNullTo(this) { it.stepImagePath }
                }

                val targetId = db.withTransaction {
                    val id = if (recipe.id != 0L) {
                        dao.updateRecipe(recipe)
                        recipe.id
                    } else {
                        dao.insertRecipe(recipe)
                    }
                    dao.deleteIngredientsByRecipeId(id)
                    dao.insertIngredients(ingredients.map { it.copy(recipeId = id) })
                    dao.deleteStepsByRecipeId(id)
                    dao.insertSteps(steps.map { it.copy(recipeId = id) })
                    id
                }

                val newImagePaths = buildSet {
                    recipe.imagePath?.let { add(it) }
                    steps.mapNotNullTo(this) { it.stepImagePath }
                }
                (oldImagePaths - newImagePaths).forEach { orphanedPath ->
                    ImageStorage.deleteImage(orphanedPath)
                }

                targetId
            }
            loadRecipe(savedRecipeId)
            syncMealPlanToWeb()
        }
    }

    fun deleteRecipe(recipe: Recipe) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                ImageStorage.deleteImage(recipe.imagePath)
                
                val details = dao.getRecipeById(recipe.id).firstOrNull()
                details?.steps?.forEach { step ->
                    ImageStorage.deleteImage(step.stepImagePath)
                }
                
                dao.deleteRecipe(recipe)
            }
            syncMealPlanToWeb()
        }
    }

    fun updateServings(recipeId: Long, servings: Int) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.updateRecipeServings(recipeId, servings)
            }
        }
    }

    fun addCustomMealPlan(customTitle: String, date: String) {
        if (customTitle.isBlank()) return
        val cleanTitle = customTitle.trim()
        val matchingWish = _recipeWishes.value.find { wish ->
            wish.title.equals(cleanTitle, ignoreCase = true)
        }
        if (matchingWish != null) {
            _recipeWishes.value = _recipeWishes.value.filter { it.id != matchingWish.id }
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.insertMealPlan(
                    MealPlan(
                        recipeId = null,
                        customTitle = cleanTitle,
                        date = date,
                        mealType = "Custom"
                    )
                )
            }
            syncMealPlanToWeb()
        }
    }

    fun addMealPlan(
        recipe: Recipe,
        date: String,
        selectedIngredients: List<Ingredient>,
        scaleFactor: Double = 1.0
    ) {
        val matchingWish = _recipeWishes.value.find { wish ->
            (wish.recipeId != null && wish.recipeId == recipe.id) ||
            wish.title.equals(recipe.title, ignoreCase = true)
        }
        if (matchingWish != null) {
            _recipeWishes.value = _recipeWishes.value.filter { it.id != matchingWish.id }
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.withTransaction {
                    dao.insertMealPlan(
                        MealPlan(
                            recipeId = recipe.id,
                            date = date,
                            mealType = "General"
                        )
                    )

                    val existingItems = dao.getAllShoppingItemsListSync().toMutableList()

                    selectedIngredients.forEach { selected ->
                        val scaledQty = selected.quantity * scaleFactor
                        val cleanName = selected.name.trim()
                        val cleanUnit = selected.unit.trim()

                        val matchIndex = existingItems.indexOfFirst { item ->
                            !item.isBought &&
                                item.name.equals(cleanName, ignoreCase = true) &&
                                item.unit.equals(cleanUnit, ignoreCase = true)
                        }

                        if (matchIndex != -1) {
                            val updatedItem = existingItems[matchIndex].copy(
                                quantity = existingItems[matchIndex].quantity + scaledQty
                            )
                            dao.updateShoppingItem(updatedItem)
                            existingItems[matchIndex] = updatedItem
                        } else {
                            val newItem = ShoppingListItem(
                                name = cleanName,
                                quantity = scaledQty,
                                unit = cleanUnit,
                                originRecipe = recipe.title
                            )
                            val newId = dao.insertShoppingItem(newItem)
                            existingItems.add(newItem.copy(id = newId))
                        }
                    }
                }
            }
            syncMealPlanToWeb()
        }
    }

    fun moveMealPlan(mealPlanId: Long, newDate: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.updateMealPlanDate(mealPlanId, newDate)
            }
            syncMealPlanToWeb()
        }
    }

    fun deleteMealPlan(mealPlan: MealPlan) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.deleteMealPlan(mealPlan)
            }
            syncMealPlanToWeb()
        }
    }

    fun toggleShoppingItemBought(item: ShoppingListItem) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.updateShoppingItem(item.copy(isBought = !item.isBought))
            }
        }
    }

    fun addCustomShoppingItem(name: String, quantity: Double, unit: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.insertShoppingItem(
                    ShoppingListItem(
                        name = name.trim(),
                        quantity = quantity,
                        unit = unit.trim(),
                        originRecipe = null
                    )
                )
            }
        }
    }

    fun updateShoppingItem(item: ShoppingListItem) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.updateShoppingItem(item)
            }
        }
    }

    fun deleteShoppingItem(item: ShoppingListItem) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.deleteShoppingItem(item)
            }
        }
    }

    fun clearBoughtShoppingItems() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                dao.clearBoughtShoppingItems()
            }
        }
    }

    fun exportBackup(destUri: Uri, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = BackupUtil.exportBackup(getApplication(), destUri)
            onResult(success)
        }
    }

    fun importBackup(srcUri: Uri, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            _isLoading.value = true
            val success = BackupUtil.importBackup(getApplication(), srcUri)
            _isLoading.value = false
            if (success) {
                syncMealPlanToWeb()
            }
            onResult(success)
        }
    }

    private suspend fun syncMealPlanToWeb() = withContext(Dispatchers.IO) {
        try {
            processPastMealPlansInternal()

            val days = getNext5Days()
            val allPlans = dao.getAllMealPlans().firstOrNull() ?: emptyList()
            val mealPlansByDate = allPlans.groupBy { it.mealPlan.date }
            val recipesList = dao.getAllRecipes().firstOrNull() ?: emptyList()
            
            val remoteData = WebSyncUtil.fetchDataFromWeb()
            if (!isWishesLoaded) {
                _recipeWishes.value = remoteData.wishes
                isWishesLoaded = true
            }
            val activeWishes = _recipeWishes.value

            // Sync remote ratings into Room database so they are saved locally
            if (remoteData.ratings.isNotEmpty()) {
                val roomRatings = remoteData.ratings.map { r ->
                    RecipeRating(
                        id = r.id,
                        recipeId = r.recipeId,
                        title = r.title,
                        rating = r.rating,
                        date = r.date,
                        comment = r.comment,
                        timestamp = r.timestamp
                    )
                }
                dao.insertRatings(roomRatings)
            }

            // Read all saved ratings from Room database
            val localRatings = dao.getAllRatingsSync()
            val ratingEntries = localRatings.map { r ->
                WebSyncUtil.RatingEntry(
                    id = r.id,
                    recipeId = r.recipeId,
                    title = r.title,
                    rating = r.rating,
                    date = r.date,
                    comment = r.comment,
                    timestamp = r.timestamp
                )
            }

            val todayIso = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
            val historyFromDb = dao.getRecentMealHistorySync(15)
                .filter { it.date < todayIso }

            val historyEntries = if (historyFromDb.isNotEmpty()) {
                historyFromDb.take(7).map {
                    WebSyncUtil.HistoryEntry(
                        title = it.title,
                        date = it.date,
                        isRecipe = it.recipeId != null,
                        recipeId = it.recipeId
                    )
                }
            } else {
                val isoFormatter = DateTimeFormatter.ISO_LOCAL_DATE
                recipesList.filter { it.recipe.lastCooked > 0 }
                    .sortedByDescending { it.recipe.lastCooked }
                    .mapNotNull {
                        val dateStr = Instant.ofEpochMilli(it.recipe.lastCooked)
                            .atZone(ZoneId.systemDefault())
                            .toLocalDate()
                            .format(isoFormatter)
                        if (dateStr < todayIso) {
                            WebSyncUtil.HistoryEntry(
                                title = it.recipe.title,
                                date = dateStr,
                                isRecipe = true,
                                recipeId = it.recipe.id
                            )
                        } else null
                    }
                    .take(7)
            }

            WebSyncUtil.syncMealPlanToWeb(
                daySlots = days,
                mealPlansByDate = mealPlansByDate,
                allRecipes = recipesList,
                existingWishes = activeWishes,
                mealHistory = historyEntries,
                existingRatings = ratingEntries
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
