package com.android.cookarchive.data.dao

import androidx.room.*
import com.android.cookarchive.data.entities.Ingredient
import com.android.cookarchive.data.entities.InstructionStep
import com.android.cookarchive.data.entities.MealHistoryItem
import com.android.cookarchive.data.entities.MealPlan
import com.android.cookarchive.data.entities.MealPlanWithRecipe
import com.android.cookarchive.data.entities.Recipe
import com.android.cookarchive.data.entities.RecipeRating
import com.android.cookarchive.data.entities.RecipeWithDetails
import com.android.cookarchive.data.entities.ShoppingListItem
import kotlinx.coroutines.flow.Flow

@Dao
interface RecipeDao {
    @Transaction
    @Query("SELECT * FROM recipes")
    fun getAllRecipes(): Flow<List<RecipeWithDetails>>

    @Transaction
    @Query("SELECT * FROM recipes")
    fun getAllRecipesListSync(): List<RecipeWithDetails>

    @Transaction
    @Query("SELECT * FROM recipes WHERE id = :id")
    fun getRecipeById(id: Long): Flow<RecipeWithDetails?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertRecipe(recipe: Recipe): Long

    @Update
    fun updateRecipe(recipe: Recipe): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertIngredients(ingredients: List<Ingredient>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertSteps(steps: List<InstructionStep>): List<Long>

    @Query("DELETE FROM ingredients WHERE recipeId = :recipeId")
    fun deleteIngredientsByRecipeId(recipeId: Long)

    @Query("DELETE FROM instruction_steps WHERE recipeId = :recipeId")
    fun deleteStepsByRecipeId(recipeId: Long)

    @Delete
    fun deleteRecipe(recipe: Recipe): Int

    // Meal Plan queries
    @Transaction
    @Query("SELECT * FROM meal_plans ORDER BY date ASC")
    fun getAllMealPlans(): Flow<List<MealPlanWithRecipe>>

    @Transaction
    @Query("SELECT * FROM meal_plans ORDER BY date ASC")
    fun getAllMealPlansListSync(): List<MealPlanWithRecipe>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertMealPlan(mealPlan: MealPlan): Long

    @Query("UPDATE meal_plans SET date = :newDate WHERE id = :id")
    fun updateMealPlanDate(id: Long, newDate: String)

    @Delete
    fun deleteMealPlan(mealPlan: MealPlan)

    @Transaction
    @Query("SELECT * FROM meal_plans WHERE date < :todayIso")
    fun getPastMealPlansSync(todayIso: String): List<MealPlanWithRecipe>

    @Query("DELETE FROM meal_plans WHERE date < :todayIso")
    fun deletePastMealPlans(todayIso: String)

    @Query("UPDATE recipes SET cookCount = cookCount + 1, lastCooked = MAX(lastCooked, :lastCookedMs) WHERE id = :recipeId")
    fun updateRecipeCookStats(recipeId: Long, lastCookedMs: Long)

    @Query("UPDATE recipes SET currentServings = :servings WHERE id = :recipeId")
    fun updateRecipeServings(recipeId: Long, servings: Int)

    // Meal History queries
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertMealHistory(item: MealHistoryItem): Long

    @Query("SELECT * FROM meal_history ORDER BY date DESC, id DESC LIMIT :limit")
    fun getRecentMealHistorySync(limit: Int = 7): List<MealHistoryItem>

    @Query("DELETE FROM meal_history WHERE id NOT IN (SELECT id FROM meal_history ORDER BY date DESC, id DESC LIMIT 30)")
    fun trimMealHistory()

    // Rating queries
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertRatings(ratings: List<RecipeRating>)

    @Query("SELECT * FROM recipe_ratings")
    fun getAllRatings(): Flow<List<RecipeRating>>

    @Query("SELECT * FROM recipe_ratings")
    fun getAllRatingsSync(): List<RecipeRating>

    // Shopping List queries
    @Query("SELECT * FROM shopping_list_items ORDER BY isBought ASC, name ASC")
    fun getAllShoppingItems(): Flow<List<ShoppingListItem>>

    @Query("SELECT * FROM shopping_list_items")
    fun getAllShoppingItemsListSync(): List<ShoppingListItem>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertShoppingItem(item: ShoppingListItem): Long

    @Update
    fun updateShoppingItem(item: ShoppingListItem)

    @Delete
    fun deleteShoppingItem(item: ShoppingListItem)

    @Query("DELETE FROM shopping_list_items WHERE isBought = 1")
    fun clearBoughtShoppingItems()
}
