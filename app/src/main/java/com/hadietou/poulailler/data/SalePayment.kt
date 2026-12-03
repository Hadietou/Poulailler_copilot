package com.hadietou.poulailler.data

import androidx.room.TypeConverter
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/** Un versement (acompte) reçu pour une vente. */
data class SalePayment(
    val date: Long,
    val amount: Double
)

class SalePaymentConverters {
    private val gson = Gson()

    @TypeConverter
    fun fromPayments(list: List<SalePayment>?): String = gson.toJson(list ?: emptyList<SalePayment>())

    @TypeConverter
    fun toPayments(json: String?): List<SalePayment> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            gson.fromJson(json, object : TypeToken<List<SalePayment>>() {}.type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}
