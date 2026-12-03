package com.hadietou.poulailler.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "egg_sales")
data class EggSale(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val userId: String,
    val date: Long,
    val quantity: Int,
    val pricePerUnit: Double,
    val totalPrice: Double,
    val buyer: String? = null,
    val phoneNumber: String? = null,
    val isPaid: Boolean = false,
    val firestoreId: String? = null,
    val farmId: String? = null,
    val batchId: String? = null,
    /** Versements reçus (paiement par tranches). Vide pour les anciennes ventes. */
    val payments: List<SalePayment> = emptyList()
) {
    /**
     * Montant déjà encaissé. Une ancienne vente marquée « payée » sans détail
     * de versements est considérée comme intégralement payée.
     */
    val amountPaid: Double
        get() = if (payments.isEmpty() && isPaid) totalPrice else payments.sumOf { it.amount }

    val remaining: Double
        get() = (totalPrice - amountPaid).coerceAtLeast(0.0)

    val isFullyPaid: Boolean
        get() = isPaid || (totalPrice > 0 && remaining < 0.01)

    val isPartiallyPaid: Boolean
        get() = !isFullyPaid && amountPaid > 0.0
}
