package com.rubidiumclient.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

object LocationStore {

    enum class Category(val displayName: String) {
        TRAVEL("Travel"),
        HUNT("Hunt")
    }

    data class SavedLocation(
        val name: String,
        val x: Float,
        val y: Float,
        val z: Float,
        val category: Category,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val list = CopyOnWriteArrayList<SavedLocation>()

    private val _locations = MutableStateFlow<List<SavedLocation>>(emptyList())
    val locations: StateFlow<List<SavedLocation>> = _locations.asStateFlow()

    fun add(name: String, x: Float, y: Float, z: Float, category: Category) {
        list.add(0, SavedLocation(name, x, y, z, category))
        _locations.value = list.toList()
    }

    fun remove(location: SavedLocation) {
        list.remove(location)
        _locations.value = list.toList()
    }

    fun clear(category: Category? = null) {
        if (category == null) list.clear() else list.removeAll { it.category == category }
        _locations.value = list.toList()
    }

    fun all(): List<SavedLocation> = list.toList()
}
