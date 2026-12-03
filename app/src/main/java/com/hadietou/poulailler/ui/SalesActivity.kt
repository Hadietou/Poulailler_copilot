package com.hadietou.poulailler.ui

import com.hadietou.poulailler.util.NumberFormats
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hadietou.poulailler.R
import com.hadietou.poulailler.BuildConfig
import com.hadietou.poulailler.data.AppDatabase
import com.hadietou.poulailler.data.EggSale
import com.hadietou.poulailler.data.SalePayment
import com.hadietou.poulailler.databinding.ActivitySalesBinding
import com.hadietou.poulailler.databinding.DialogAddSaleBinding
import com.hadietou.poulailler.databinding.DialogSalePaymentsBinding
import com.hadietou.poulailler.databinding.ItemSaleBinding
import com.hadietou.poulailler.repository.FirebaseRepository
import com.google.android.material.navigation.NavigationView
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import com.hadietou.poulailler.util.DrawerSubmenuController
import com.hadietou.poulailler.util.NavMenuStyler
import com.hadietou.poulailler.util.NetworkStatusMonitor

class SalesActivity : AppCompatActivity(), NavigationView.OnNavigationItemSelectedListener {

    private lateinit var binding: ActivitySalesBinding
    private var selectedDate: Calendar = Calendar.getInstance()
    private var userId: String? = null
    private var userRole: String = "AGENT"
    private var currency: String = "MRU"
    private var selectedBatchId: String? = null
    private val firebaseRepo = FirebaseRepository()
    private lateinit var adapter: SaleAdapter
    
    private var allSales: List<EggSale> = emptyList()
    private var isShowingAll = false
    private var isBlocked = false
    private var searchQuery: String = ""
    
    private val drawerSubmenus = DrawerSubmenuController(DrawerSubmenuController.Submenu.EGG)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySalesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        NetworkStatusMonitor.observe(this, binding.root)

        userId = intent.getStringExtra("userIdString") ?: FirebaseAuth.getInstance().currentUser?.uid
        userRole = intent.getStringExtra("role") ?: "AGENT"
        selectedBatchId = intent.getStringExtra("selectedBatchId")

        setupNavigation()
        loadCurrency()
        setupRecyclerView()
        observeSales()
        checkAccessStatus()

        binding.fabAddSale.setOnClickListener {
            if (isBlocked) { showBlockingDialog(); return@setOnClickListener }
            showAddSaleDialog()
        }

        binding.btnShowMore.setOnClickListener {
            isShowingAll = true
            refreshDisplay()
        }

        binding.etSearchSales.addTextChangedListener { text ->
            searchQuery = text?.toString().orEmpty()
            refreshDisplay()
        }
    }

    private fun checkAccessStatus() {
        lifecycleScope.launch {
            val blocked = firebaseRepo.isFarmAccessBlocked()
            isBlocked = blocked
            if (blocked) {
                withContext(Dispatchers.Main) {
                    binding.fabAddSale.visibility = View.GONE
                    showBlockingDialog()
                }
            }
        }
    }

    private fun showBlockingDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Mode Lecture Seule")
            .setMessage("Veuillez envoyer un email à hadietou@gmail.com pour lui demander de valider la ferme afin de continuer à utiliser l'application. En attendant, vous pouvez uniquement consulter vos données.")
            .setCancelable(true)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun setupNavigation() {
        setSupportActionBar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { onBackPressed() }

        binding.navigationView.setNavigationItemSelectedListener(this)

        rebuildDrawerMenu()
        updateNavHeader()
    }

    /**
     * NavigationView n'affiche pas toujours de manière fiable un item dont on vient
     * de changer la visibilité de groupe (menu.setGroupVisible) une fois déjà rendu à l'écran :
     * on force donc une reconstruction complète du menu avant de réappliquer les états courants.
     */
    private fun rebuildDrawerMenu() {
        val nav = binding.navigationView
        nav.menu.clear()
        nav.inflateMenu(R.menu.drawer_menu)
        val menu = nav.menu
        menu.findItem(R.id.nav_users)?.isVisible = userRole == "RESPONSABLE"
        menu.findItem(R.id.nav_expenses)?.isVisible = userRole == "RESPONSABLE"
        drawerSubmenus.applyGroupVisibility(menu)
        refreshDrawerMenuStyle()
    }

    private fun refreshDrawerMenuStyle() {
        NavMenuStyler.style(
            binding.navigationView,
            this,
            defaultIconTintRes = R.color.text_secondary,
            parents = drawerSubmenus.parentsForStyler(),
            children = DrawerSubmenuController.CHILD_ITEM_IDS
        )
    }

    private fun setupRecyclerView() {
        adapter = SaleAdapter(currency, { sale ->
            if (isBlocked) { showBlockingDialog(); return@SaleAdapter }
            if (userRole == "RESPONSABLE") {
                showEditSaleDialog(sale)
            }
        }, { sale ->
            if (isBlocked) { showBlockingDialog(); return@SaleAdapter }
            showPaymentsDialog(sale)
        })
        binding.rvSalesHistory.layoutManager = LinearLayoutManager(this)
        binding.rvSalesHistory.adapter = adapter
    }

    private fun fmt(amount: Double): String = NumberFormats.plain().format(Math.round(amount))

    /** Enregistre la nouvelle liste de versements et recalcule le statut « payé ». */
    private fun saveSalePayments(sale: EggSale, newPayments: List<SalePayment>, onDone: (() -> Unit)? = null) {
        val total = newPayments.sumOf { it.amount }
        val updated = sale.copy(
            payments = newPayments.sortedBy { it.date },
            isPaid = sale.totalPrice > 0 && total >= sale.totalPrice - 0.01
        )
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                firebaseRepo.updateSale(updated)
                withContext(Dispatchers.Main) { onDone?.invoke() }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@SalesActivity, "Erreur paiement : ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Fenêtre de gestion du paiement d'une vente : versements par tranches,
     * solde du reste, ou remise à « non payé ».
     */
    private fun showPaymentsDialog(sale: EggSale) {
        val d = DialogSalePaymentsBinding.inflate(LayoutInflater.from(this))
        val dialog = AlertDialog.Builder(this).setView(d.root).create()
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

        // Ancienne vente marquée « payée » sans détail : on matérialise un versement unique
        val legacyPaid = sale.payments.isEmpty() && sale.isPaid
        val payments = if (legacyPaid) mutableListOf(SalePayment(sale.date, sale.totalPrice))
                       else sale.payments.sortedBy { it.date }.toMutableList()

        d.tvPaymentClient.text = sale.buyer ?: "Client anonyme"
        d.tvPayTotal.text = "${fmt(sale.totalPrice)} $currency"
        val paid = payments.sumOf { it.amount }
        val remaining = (sale.totalPrice - paid).coerceAtLeast(0.0)
        d.tvPayPaid.text = fmt(paid)
        d.tvPayRemaining.text = fmt(remaining)
        d.tvPayRemaining.setTextColor(getColor(if (remaining < 0.01) R.color.emerald_soft else R.color.error))
        d.progressPayment.progress =
            if (sale.totalPrice > 0) ((paid / sale.totalPrice) * 100).toInt().coerceIn(0, 100) else 0

        // Historique des versements (appui long = supprimer)
        d.llPayments.removeAllViews()
        d.tvNoPayment.visibility = if (payments.isEmpty()) View.VISIBLE else View.GONE
        payments.forEachIndexed { index, p ->
            val row = TextView(this).apply {
                text = "${index + 1}.  ${sdf.format(Date(p.date))}  —  ${fmt(p.amount)} $currency"
                setTextColor(getColor(R.color.text_primary))
                textSize = 13f
                setPadding(0, 12, 0, 12)
                if (!legacyPaid) {
                    setOnLongClickListener {
                        AlertDialog.Builder(this@SalesActivity)
                            .setTitle("Supprimer ce versement ?")
                            .setMessage("${fmt(p.amount)} $currency du ${sdf.format(Date(p.date))}")
                            .setPositiveButton("Supprimer") { _, _ ->
                                val newList = payments.toMutableList().apply { removeAt(index) }
                                saveSalePayments(sale, newList) {
                                    Toast.makeText(this@SalesActivity, "Versement supprimé", Toast.LENGTH_SHORT).show()
                                    dialog.dismiss()
                                }
                            }
                            .setNegativeButton("Annuler", null)
                            .show()
                        true
                    }
                }
            }
            d.llPayments.addView(row)
        }

        // Nouveau versement : masqué si la vente est déjà soldée
        if (remaining < 0.01) {
            d.llNewPayment.visibility = View.GONE
        } else {
            d.tilPaymentAmount.hint = "Montant versé ($currency)"
            d.tilPaymentAmount.helperText = "Reste à payer : ${fmt(remaining)} $currency"
            var payDate = Calendar.getInstance()
            d.etPaymentDate.setText(sdf.format(payDate.time))
            d.etPaymentDate.setOnClickListener {
                DatePickerDialog(this, { _, y, m, day ->
                    payDate = Calendar.getInstance().apply { set(y, m, day) }
                    d.etPaymentDate.setText(sdf.format(payDate.time))
                }, payDate.get(Calendar.YEAR), payDate.get(Calendar.MONTH), payDate.get(Calendar.DAY_OF_MONTH)).show()
            }

            d.btnAddPayment.setOnClickListener {
                val amount = d.etPaymentAmount.text.toString().replace(',', '.').replace(" ", "").toDoubleOrNull()
                if (amount == null || amount <= 0) {
                    d.tilPaymentAmount.error = "Montant invalide"
                    return@setOnClickListener
                }
                if (amount > remaining + 0.01) {
                    d.tilPaymentAmount.error = "Dépasse le reste à payer (${fmt(remaining)})"
                    return@setOnClickListener
                }
                saveSalePayments(sale, payments + SalePayment(payDate.timeInMillis, amount)) {
                    val left = remaining - amount
                    val msg = if (left < 0.01) "Vente soldée ✔" else "Versement enregistré — reste ${fmt(left)} $currency"
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                }
            }

            d.btnPayAll.setOnClickListener {
                saveSalePayments(sale, payments + SalePayment(payDate.timeInMillis, remaining)) {
                    Toast.makeText(this, "Vente soldée ✔", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            }
        }

        // Remise à zéro (tout effacer)
        if (payments.isEmpty()) {
            d.btnResetPayments.visibility = View.GONE
        } else {
            d.btnResetPayments.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Remettre en « non payé » ?")
                    .setMessage("Tous les versements de cette vente seront effacés.")
                    .setPositiveButton("Confirmer") { _, _ ->
                        saveSalePayments(sale, emptyList()) {
                            Toast.makeText(this, "Vente remise en non payé", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                        }
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            }
        }

        dialog.show()
    }

    private fun observeSales() {
        lifecycleScope.launch {
            firebaseRepo.getSalesFlow().collectLatest { list ->
                allSales = if (selectedBatchId != null) {
                    list.filter { it.batchId == selectedBatchId }
                } else {
                    list
                }
                refreshDisplay()
            }
        }
    }

    private fun refreshDisplay() {
        val filtered = if (searchQuery.isBlank()) {
            allSales
        } else {
            allSales.filter { it.buyer?.contains(searchQuery, ignoreCase = true) == true }
        }
        val toDisplay = if (isShowingAll) filtered else filtered.take(10)
        adapter.updateCurrency(currency)
        adapter.submitList(toDisplay)
        binding.btnShowMore.visibility = if (!isShowingAll && filtered.size > 10) View.VISIBLE else View.GONE
        binding.tvEmptyState.text = if (allSales.isEmpty()) {
            "Aucune vente enregistrée pour le moment."
        } else {
            "Aucune vente ne correspond à la recherche."
        }
        binding.tvEmptyState.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.rvSalesHistory.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateNavHeader() {
        val headerView = binding.navigationView.getHeaderView(0)
        val tvUsername = headerView.findViewById<TextView>(R.id.tvUsername)
        val tvUserRole = headerView.findViewById<TextView>(R.id.tvUserRole)
        val tvAppVersion = headerView.findViewById<TextView>(R.id.tvAppVersion)

        tvAppVersion?.text = "v${BuildConfig.VERSION_NAME}"

        lifecycleScope.launch {
            val uid = userId ?: FirebaseAuth.getInstance().currentUser?.uid
            if (uid != null) {
                val profile = firebaseRepo.getUserProfile(uid)
                withContext(Dispatchers.Main) {
                    tvUsername.text = profile?.username?.uppercase() ?: "UTILISATEUR"
                    tvUserRole.text = userRole
                }
            }
        }
    }

    private fun loadCurrency() {
        lifecycleScope.launch {
            val info = firebaseRepo.getFarmInfo()
            withContext(Dispatchers.Main) {
                currency = info?.currency ?: "MRU"
                adapter.updateCurrency(currency)
            }
        }
    }

    private fun showAddSaleDialog() {
        val dialogBinding = DialogAddSaleBinding.inflate(LayoutInflater.from(this))
        val dialog = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.tilUnitPrice.hint = "Prix par tablette ($currency)"
        
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
        dialogBinding.etSaleDate.setText(sdf.format(selectedDate.time))
        selectedDate = Calendar.getInstance()

        dialogBinding.etSaleDate.setOnClickListener {
            DatePickerDialog(this, { _, year, month, day ->
                val tempCal = Calendar.getInstance()
                tempCal.set(year, month, day)
                selectedDate = tempCal
                dialogBinding.etSaleDate.setText(sdf.format(tempCal.time))
            }, selectedDate.get(Calendar.YEAR), selectedDate.get(Calendar.MONTH), selectedDate.get(Calendar.DAY_OF_MONTH)).show()
        }

        dialogBinding.btnSaveSale.setOnClickListener {
            val traysCount = dialogBinding.etQuantity.text.toString().toIntOrNull()
            val trayPrice = dialogBinding.etUnitPrice.text.toString().toDoubleOrNull()
            val buyer = dialogBinding.etBuyer.text.toString()
            val phone = dialogBinding.etPhoneNumber.text.toString()
            val advanceText = dialogBinding.etAdvance.text.toString().replace(',', '.').replace(" ", "")
            val advance = if (advanceText.isBlank()) 0.0 else advanceText.toDoubleOrNull()

            if (traysCount == null || trayPrice == null) {
                Toast.makeText(this, "Veuillez remplir les champs obligatoires", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val totalEggs = traysCount * 30
            val unitPriceEgg = trayPrice / 30.0
            val totalPrice = traysCount * trayPrice

            if (advance == null || advance < 0 || advance > totalPrice + 0.01) {
                dialogBinding.tilAdvance.error = "Montant invalide (max ${fmt(totalPrice)})"
                return@setOnClickListener
            }
            val initialPayments = if (advance > 0) listOf(SalePayment(selectedDate.timeInMillis, advance)) else emptyList()

            val sale = EggSale(
                userId = userId ?: "",
                date = selectedDate.timeInMillis,
                quantity = totalEggs,
                pricePerUnit = unitPriceEgg,
                totalPrice = totalPrice,
                buyer = if (buyer.isBlank()) null else buyer,
                phoneNumber = if (phone.isBlank()) null else phone,
                isPaid = advance > 0 && advance >= totalPrice - 0.01,
                batchId = selectedBatchId,
                payments = initialPayments
            )

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    firebaseRepo.addSale(sale)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@SalesActivity, "Vente enregistrée !", Toast.LENGTH_LONG).show()
                        dialog.dismiss()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@SalesActivity, e.message ?: "Erreur", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        dialog.show()
    }

    private fun showEditSaleDialog(sale: EggSale) {
        val dialogBinding = DialogAddSaleBinding.inflate(LayoutInflater.from(this))
        val dialog = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.tilUnitPrice.hint = "Prix par tablette ($currency)"
        
        val trays = sale.quantity / 30
        val trayPrice = sale.pricePerUnit * 30

        dialogBinding.etQuantity.setText(trays.toString())
        dialogBinding.etUnitPrice.setText(trayPrice.toString())
        dialogBinding.etBuyer.setText(sale.buyer ?: "")
        dialogBinding.etPhoneNumber.setText(sale.phoneNumber ?: "")
        // Les versements se gèrent via l'icône de statut, pas ici
        dialogBinding.tilAdvance.visibility = View.GONE
        
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
        dialogBinding.etSaleDate.setText(sdf.format(Date(sale.date)))
        var editDateMs = sale.date

        dialogBinding.etSaleDate.setOnClickListener {
            val dCal = Calendar.getInstance().apply { timeInMillis = sale.date }
            DatePickerDialog(this, { _, year, month, day ->
                val tempCal = Calendar.getInstance()
                tempCal.set(year, month, day)
                editDateMs = tempCal.timeInMillis
                dialogBinding.etSaleDate.setText(sdf.format(tempCal.time))
            }, dCal.get(Calendar.YEAR), dCal.get(Calendar.MONTH), dCal.get(Calendar.DAY_OF_MONTH)).show()
        }

        dialogBinding.btnSaveSale.text = "MODIFIER"
        dialogBinding.btnSaveSale.setOnClickListener {
            val traysCount = dialogBinding.etQuantity.text.toString().toIntOrNull()
            val trayPriceInput = dialogBinding.etUnitPrice.text.toString().toDoubleOrNull()
            val buyer = dialogBinding.etBuyer.text.toString()
            val phone = dialogBinding.etPhoneNumber.text.toString()

            if (traysCount == null || trayPriceInput == null) {
                Toast.makeText(this, "Champs obligatoires", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val totalEggs = traysCount * 30
            val unitPriceEgg = trayPriceInput / 30.0
            val totalPrice = traysCount * trayPriceInput

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val updatedSale = sale.copy(
                        date = editDateMs,
                        quantity = totalEggs,
                        pricePerUnit = unitPriceEgg,
                        totalPrice = totalPrice,
                        buyer = if (buyer.isBlank()) null else buyer,
                        phoneNumber = if (phone.isBlank()) null else phone,
                        // Si la vente est payée par tranches, le statut suit le nouveau total
                        isPaid = if (sale.payments.isEmpty()) sale.isPaid
                                 else sale.payments.sumOf { it.amount } >= totalPrice - 0.01
                    )
                    firebaseRepo.updateSale(updatedSale)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@SalesActivity, "Vente modifiée", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@SalesActivity, e.message ?: "Erreur", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val paymentsButton = TextView(this).apply {
            text = if (sale.isFullyPaid) "VOIR LES PAIEMENTS" else "ENCAISSER UN VERSEMENT"
            setPadding(0, 40, 0, 0)
            setTextColor(getColor(R.color.primary))
            gravity = android.view.Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setOnClickListener {
                dialog.dismiss()
                showPaymentsDialog(sale)
            }
        }
        (dialogBinding.root as ViewGroup).addView(paymentsButton)

        val deleteButton = TextView(this).apply {
            text = "SUPPRIMER CETTE VENTE"
            setPadding(0, 48, 0, 0)
            setTextColor(getColor(R.color.error))
            gravity = android.view.Gravity.CENTER
            setOnClickListener {
                AlertDialog.Builder(this@SalesActivity)
                    .setTitle("Suppression")
                    .setMessage("Voulez-vous vraiment supprimer cette vente ?")
                    .setPositiveButton("Supprimer") { _, _ ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            try {
                                if (sale.firestoreId != null) {
                                    firebaseRepo.deleteSale(sale.firestoreId)
                                }
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(this@SalesActivity, "Vente supprimée", Toast.LENGTH_SHORT).show()
                                    dialog.dismiss()
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(this@SalesActivity, e.message ?: "Erreur", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            }
        }
        (dialogBinding.root as ViewGroup).addView(deleteButton)

        dialog.show()
    }

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        if (isBlocked && item.itemId != R.id.nav_logout && item.itemId != R.id.nav_dashboard && item.itemId != R.id.nav_delete_account) {
            showBlockingDialog()
            return false
        }
        if (drawerSubmenus.handleParentClick(item.itemId)) {
            rebuildDrawerMenu()
            return true
        }

        when (item.itemId) {
            R.id.nav_dashboard -> {
                val intent = Intent(this, DashboardActivity::class.java)
                intent.putExtra("role", userRole)
                intent.putExtra("userIdString", userId)
                startActivity(intent)
                finish()
            }
            R.id.nav_users -> {
                val intent = Intent(this, ResponsableActivity::class.java)
                intent.putExtra("role", userRole)
                intent.putExtra("userIdString", userId)
                startActivity(intent)
            }
            R.id.nav_collect -> {
                val intent = Intent(this, AgentActivity::class.java)
                intent.putExtra("userIdString", userId)
                intent.putExtra("role", userRole)
                intent.putExtra("selectedBatchId", selectedBatchId)
                startActivity(intent)
            }
            R.id.nav_vaccines -> {
                val intent = Intent(this, HealthDashboardActivity::class.java)
                intent.putExtra("role", userRole)
                intent.putExtra("userIdString", userId)
                intent.putExtra("selectedBatchId", selectedBatchId)
                startActivity(intent)
            }
            R.id.nav_expenses -> {
                val intent = Intent(this, ExpensesActivity::class.java)
                intent.putExtra("role", userRole)
                intent.putExtra("userIdString", userId)
                intent.putExtra("selectedBatchId", selectedBatchId)
                startActivity(intent)
            }
            R.id.nav_settings -> {
                val intent = Intent(this, FarmInfoActivity::class.java)
                intent.putExtra("role", userRole)
                intent.putExtra("userIdString", userId)
                startActivity(intent)
            }
            R.id.nav_sales -> {}
            R.id.nav_mortality -> {
                val intent = Intent(this, MortalityActivity::class.java)
                intent.putExtra("userIdString", userId)
                intent.putExtra("role", userRole)
                intent.putExtra("selectedBatchId", selectedBatchId)
                startActivity(intent)
            }
            R.id.nav_treatments -> {
                val intent = Intent(this, TreatmentActivity::class.java)
                intent.putExtra("userIdString", userId)
                intent.putExtra("role", userRole)
                intent.putExtra("selectedBatchId", selectedBatchId)
                startActivity(intent)
            }
            R.id.nav_diseases -> {
                val intent = Intent(this, DiseaseActivity::class.java)
                intent.putExtra("userIdString", userId)
                intent.putExtra("role", userRole)
                intent.putExtra("selectedBatchId", selectedBatchId)
                startActivity(intent)
            }
            R.id.nav_delete_account -> {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.delete_account_url)))
                startActivity(intent)
            }
            R.id.nav_logout -> {
                NavMenuStyler.confirmLogout(this) {
                    FirebaseAuth.getInstance().signOut()
                    val intent = Intent(this, LoginActivity::class.java)
                    intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    startActivity(intent)
                    finish()
                }
            }
        }
        binding.drawerLayout.closeDrawer(GravityCompat.START)
        return true
    }

    override fun onResume() {
        super.onResume()
        updateNavHeader()
        checkAccessStatus()
    }

    override fun onBackPressed() {
        if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        } else {
            super.onBackPressed()
        }
    }

    class SaleAdapter(
        private var currency: String,
        private val onItemClick: (EggSale) -> Unit,
        private val onStatusClick: (EggSale) -> Unit
    ) : RecyclerView.Adapter<SaleAdapter.ViewHolder>() {
        private var items = listOf<EggSale>()

        fun submitList(list: List<EggSale>) {
            items = list
            notifyDataSetChanged()
        }

        fun updateCurrency(newCurrency: String) {
            this.currency = newCurrency
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemSaleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.bind(item, currency, onStatusClick)
            holder.itemView.setOnClickListener { onItemClick(item) }
        }

        override fun getItemCount() = items.size

        class ViewHolder(private val binding: ItemSaleBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind(item: EggSale, currency: String, onStatusClick: (EggSale) -> Unit) {
                val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
                binding.tvDate.text = sdf.format(Date(item.date))
                binding.tvClient.text = item.buyer ?: "Client anonyme"
                
                val trays = item.quantity / 30
                val trayPrice = item.pricePerUnit * 30
                
                binding.tvDetails.text = "$trays tablettes x ${NumberFormats.plain().format(Math.round(trayPrice))}"
                binding.tvTotal.text = "${NumberFormats.plain().format(Math.round(item.totalPrice))} $currency"

                val ctx = binding.root.context
                val fmt = NumberFormats.plain()
                when {
                    item.isFullyPaid -> {
                        binding.ivPaidStatus.setImageResource(android.R.drawable.checkbox_on_background)
                        binding.ivPaidStatus.imageTintList = android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.emerald_soft))
                        binding.tvTotal.setTextColor(ctx.getColor(R.color.emerald_soft))
                        if (item.payments.size > 1) {
                            binding.tvPaymentInfo.visibility = View.VISIBLE
                            binding.tvPaymentInfo.setTextColor(ctx.getColor(R.color.emerald_soft))
                            binding.tvPaymentInfo.text = "Soldée en ${item.payments.size} versements"
                        } else {
                            binding.tvPaymentInfo.visibility = View.GONE
                        }
                    }
                    item.isPartiallyPaid -> {
                        // Payée par tranches, reste à encaisser
                        binding.ivPaidStatus.setImageResource(android.R.drawable.checkbox_off_background)
                        binding.ivPaidStatus.imageTintList = android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.earthy_orange))
                        binding.tvTotal.setTextColor(ctx.getColor(R.color.earthy_orange))
                        binding.tvPaymentInfo.visibility = View.VISIBLE
                        binding.tvPaymentInfo.setTextColor(ctx.getColor(R.color.earthy_orange))
                        binding.tvPaymentInfo.text = "Versé ${fmt.format(Math.round(item.amountPaid))} · Reste ${fmt.format(Math.round(item.remaining))} $currency"
                    }
                    else -> {
                        binding.ivPaidStatus.setImageResource(android.R.drawable.checkbox_off_background)
                        binding.ivPaidStatus.imageTintList = android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.error))
                        binding.tvTotal.setTextColor(ctx.getColor(R.color.error))
                        binding.tvPaymentInfo.visibility = View.GONE
                    }
                }

                binding.ivPaidStatus.setOnClickListener { onStatusClick(item) }
                // Bouton visible pour encaisser un versement tant que la vente n'est pas soldée
                binding.btnAddPayment.visibility = if (item.isFullyPaid) View.GONE else View.VISIBLE
                binding.btnAddPayment.setOnClickListener { onStatusClick(item) }
            }
        }
    }
}
