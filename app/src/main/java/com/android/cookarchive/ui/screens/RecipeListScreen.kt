package com.android.cookarchive.ui.screens

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.android.cookarchive.data.entities.RecipeRating
import com.android.cookarchive.data.entities.RecipeWithDetails
import com.android.cookarchive.util.PdfUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class SortMode(val label: String) {
    A_Z("Name (A to Z)"),
    HIGHEST_RATED("Highest Rated ⭐"),
    LEAST_RECENTLY_COOKED("Least Recently Cooked"),
    MOST_RECENTLY_COOKED("Recently Cooked")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecipeListScreen(
    recipes: List<RecipeWithDetails>,
    ratings: List<RecipeRating> = emptyList(),
    isLoading: Boolean,
    errorEvents: SharedFlow<String>,
    onRecipeClick: (Long) -> Unit,
    onAddRecipe: (String) -> Unit,
    onAddRecipesFromImages: (List<Bitmap>) -> Unit,
    onExportBackup: () -> Unit = {},
    onImportBackup: () -> Unit = {}
) {
    var showDialog by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    var urlText by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var sortMode by remember { mutableStateOf(SortMode.A_Z) }
    val recipeListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }

    val collator = remember {
        Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }
    }

    val filteredRecipes = remember(recipes, ratings, searchQuery, sortMode) {
        val query = searchQuery.trim()
        val filtered = recipes.filter { item ->
            query.isEmpty() ||
                item.recipe.title.contains(query, ignoreCase = true) ||
                item.recipe.category.contains(query, ignoreCase = true) ||
                item.ingredients.any { it.name.contains(query, ignoreCase = true) }
        }
        when (sortMode) {
            SortMode.A_Z -> filtered.sortedWith { r1, r2 -> collator.compare(r1.recipe.title, r2.recipe.title) }
            SortMode.HIGHEST_RATED -> {
                val ratingsByRecipeId = ratings.filter { it.recipeId != null }.groupBy { it.recipeId }
                val ratingsByTitle = ratings.groupBy { it.title.lowercase(Locale.ROOT) }
                filtered.sortedByDescending { item ->
                    val matched = buildSet {
                        ratingsByRecipeId[item.recipe.id]?.let { addAll(it) }
                        ratingsByTitle[item.recipe.title.lowercase(Locale.ROOT)]?.let { addAll(it) }
                    }
                    if (matched.isNotEmpty()) matched.map { it.rating }.average() else 0.0
                }
            }
            SortMode.LEAST_RECENTLY_COOKED -> filtered.sortedBy { it.recipe.lastCooked }
            SortMode.MOST_RECENTLY_COOKED -> filtered.sortedByDescending { it.recipe.lastCooked }
        }
    }

    LaunchedEffect(Unit) {
        errorEvents.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(sortMode) {
        recipeListState.scrollToItem(0)
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            showDialog = false
            scope.launch {
                val bitmaps = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri ->
                        try {
                            val source = ImageDecoder.createSource(context.contentResolver, uri)
                            ImageDecoder.decodeBitmap(source)
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
                if (bitmaps.isNotEmpty()) {
                    onAddRecipesFromImages(bitmaps)
                } else {
                    snackbarHostState.showSnackbar("Could not read selected image(s).")
                }
            }
        }
    }

    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { selectedUri ->
            showDialog = false
            scope.launch {
                val bitmaps = withContext(Dispatchers.IO) {
                    PdfUtil.pdfToBitmaps(context, selectedUri)
                }
                if (bitmaps.isNotEmpty()) {
                    onAddRecipesFromImages(bitmaps)
                } else {
                    snackbarHostState.showSnackbar("Could not read selected PDF.")
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Recipes") },
                actions = {
                    Box {
                        IconButton(onClick = { showSortMenu = true }) {
                            Icon(
                                Icons.AutoMirrored.Filled.Sort,
                                contentDescription = "Sort Recipes",
                                tint = if (sortMode != SortMode.A_Z) MaterialTheme.colorScheme.primary else LocalContentColor.current
                            )
                        }

                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Name (A to Z)") },
                                leadingIcon = {
                                    if (sortMode == SortMode.A_Z) {
                                        Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                onClick = {
                                    sortMode = SortMode.A_Z
                                    showSortMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Highest Rated ⭐") },
                                leadingIcon = {
                                    if (sortMode == SortMode.HIGHEST_RATED) {
                                        Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                onClick = {
                                    sortMode = SortMode.HIGHEST_RATED
                                    showSortMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Least Recently Cooked") },
                                leadingIcon = {
                                    if (sortMode == SortMode.LEAST_RECENTLY_COOKED) {
                                        Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                onClick = {
                                    sortMode = SortMode.LEAST_RECENTLY_COOKED
                                    showSortMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Recently Cooked") },
                                leadingIcon = {
                                    if (sortMode == SortMode.MOST_RECENTLY_COOKED) {
                                        Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                onClick = {
                                    sortMode = SortMode.MOST_RECENTLY_COOKED
                                    showSortMenu = false
                                }
                            )
                        }
                    }

                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More Options")
                        }

                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Export Backup (ZIP)") },
                                leadingIcon = { Icon(Icons.Default.FileDownload, contentDescription = null) },
                                onClick = {
                                    showMenu = false
                                    onExportBackup()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Import Backup (ZIP)") },
                                leadingIcon = { Icon(Icons.Default.FileUpload, contentDescription = null) },
                                onClick = {
                                    showMenu = false
                                    onImportBackup()
                                }
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (!isLoading) {
                FloatingActionButton(onClick = { showDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Add Recipe")
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                placeholder = { Text("Search recipes, categories, or ingredients...") },
                singleLine = true,
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear Search")
                        }
                    }
                }
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 0.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${filteredRecipes.size} recipe${if (filteredRecipes.size != 1) "s" else ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )

                FilterChip(
                    selected = sortMode != SortMode.A_Z,
                    onClick = { showSortMenu = true },
                    label = {
                        Text(
                            text = sortMode.label,
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    leadingIcon = {
                        Icon(
                            Icons.AutoMirrored.Filled.Sort,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
            }

            if (isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Importing Recipe...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            } else if (filteredRecipes.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (searchQuery.isEmpty()) "No recipes found. Tap + to add one!" else "No matching recipes found.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = recipeListState,
                    contentPadding = PaddingValues(bottom = 80.dp)
                ) {
                    items(filteredRecipes, key = { it.recipe.id }) { item ->
                        RecipeItem(
                            recipeWithDetails = item,
                            searchQuery = searchQuery,
                            ratings = ratings,
                            onClick = { onRecipeClick(item.recipe.id) }
                        )
                    }
                }
            }
        }

        if (showDialog) {
            AlertDialog(
                onDismissRequest = { showDialog = false },
                title = { Text("Add Recipe") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        OutlinedTextField(
                            value = urlText,
                            onValueChange = { urlText = it },
                            label = { Text("Recipe Website URL") },
                            placeholder = { Text("https://example.com/recipe") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Text(
                            text = "— OR —",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.align(Alignment.CenterHorizontally),
                            color = MaterialTheme.colorScheme.outline
                        )

                        Button(
                            onClick = { imagePickerLauncher.launch("image/*") },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Pick Recipe Photo(s)")
                        }

                        OutlinedButton(
                            onClick = { pdfPickerLauncher.launch("application/pdf") },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Pick Recipe PDF Document")
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (urlText.isNotBlank()) {
                                onAddRecipe(urlText)
                                showDialog = false
                                urlText = ""
                            }
                        },
                        enabled = urlText.isNotBlank()
                    ) {
                        Text("Import URL")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun RecipeItem(
    recipeWithDetails: RecipeWithDetails,
    searchQuery: String = "",
    ratings: List<RecipeRating> = emptyList(),
    onClick: () -> Unit
) {
    val query = searchQuery.trim()
    val matchingIngredients = remember(recipeWithDetails, query) {
        if (query.isNotEmpty() &&
            !recipeWithDetails.recipe.title.contains(query, ignoreCase = true) &&
            !recipeWithDetails.recipe.category.contains(query, ignoreCase = true)
        ) {
            recipeWithDetails.ingredients
                .filter { it.name.contains(query, ignoreCase = true) }
                .map { it.name }
        } else {
            emptyList()
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clickable { onClick() },
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AsyncImage(
                model = recipeWithDetails.recipe.imagePath,
                contentDescription = null,
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop
            )

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = recipeWithDetails.recipe.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = recipeWithDetails.recipe.category,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )

                    val itemRatings = ratings.filter {
                        (it.recipeId != null && it.recipeId == recipeWithDetails.recipe.id) ||
                        it.title.equals(recipeWithDetails.recipe.title, ignoreCase = true)
                    }
                    if (itemRatings.isNotEmpty()) {
                        val avg = itemRatings.map { it.rating }.average()
                        Text(
                            text = "⭐ " + String.format(Locale.US, "%.1f", avg),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                if (matchingIngredients.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Includes: ${matchingIngredients.joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                val lastCookedDays = formatLastCookedDays(recipeWithDetails.recipe.lastCooked)
                Text(
                    text = "Cooked ${recipeWithDetails.recipe.cookCount} times • $lastCookedDays",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

private fun formatLastCookedDays(lastCookedEpochMs: Long): String {
    if (lastCookedEpochMs == 0L) return "Never cooked"
    
    val lastCookedDate = Instant.ofEpochMilli(lastCookedEpochMs)
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
    
    val today = LocalDate.now()
    val daysAgo = ChronoUnit.DAYS.between(lastCookedDate, today)

    return when {
        daysAgo == 0L -> "Cooked today"
        daysAgo == 1L -> "Cooked yesterday"
        daysAgo > 1L -> "Cooked $daysAgo days ago"
        else -> "Cooked recently"
    }
}
