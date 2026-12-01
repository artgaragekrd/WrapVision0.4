package com.wrapvision.app

import android.content.Context
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Loads the exact class order exported with the RF-DETR model.
 * Class indexes are never inferred from alphabetical order.
 */
class WrapVisionClasses(context: Context) {
    val names: List<String>

    init {
        val json = context.assets.open("class_names.json").use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
        }
        val array = JSONArray(json)
        names = List(array.length()) { index -> array.getString(index) }
        require(names.size == EXPECTED_CLASS_COUNT) {
            "Expected $EXPECTED_CLASS_COUNT model classes, found ${names.size}"
        }
        require(names.distinct().size == names.size) {
            "class_names.json contains duplicate class names"
        }
    }

    fun indexOf(name: String): Int = names.indexOf(name)

    companion object {
        const val EXPECTED_CLASS_COUNT = 23
    }
}
