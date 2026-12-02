package com.example.unimarket

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.example.unimarket.ui.navigation.AppNavigation
import com.example.unimarket.ui.navigation.Routes
import com.example.unimarket.ui.theme.UniMarketTheme
import com.example.unimarket.data.repository.MessageRepository
import com.example.unimarket.data.repository.ProductRepository
import com.example.unimarket.data.repository.SessionRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var messageRepository: MessageRepository
    @Inject lateinit var productRepository: ProductRepository
    @Inject lateinit var sessionRepository: SessionRepository
    private var notificationRoute by mutableStateOf<String?>(null)

    private fun readNotification(intent: Intent?) {
        if (intent == null || sessionRepository.currentUserId.value == null) return
        notificationRoute = when (intent.getStringExtra("EXTRA_NAVIGATE_TO")) {
            "chat" -> {
                val product = intent.getIntExtra("EXTRA_PRODUCT_ID", 0)
                val buyer = intent.getLongExtra("EXTRA_BUYER_ID", 0L)
                if (product > 0 && buyer > 0) Routes.chat(product, buyer) else null
            }
            "my_items" -> Routes.MY_ITEMS
            "orders" -> Routes.ORDERS
            else -> null
        }
        intent.removeExtra("EXTRA_NAVIGATE_TO")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readNotification(intent)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Granted or denied – nothing else to do */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readNotification(intent)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                sessionRepository.currentUserId.collectLatest { userId ->
                    // Remap product ownership for this account before building its inbox filters.
                    productRepository.refresh()
                    coroutineScope {
                        if (userId != null) launch {
                            messageRepository.realtimeInboxUpdates().collect { }
                        }
                        productRepository.realtimeUpdates().conflate().collect { productRepository.refresh() }
                    }
                }
            }
        }
        setContent {
            UniMarketTheme {
                AppNavigation(notificationRoute = notificationRoute, onNotificationHandled = {
                    notificationRoute = null
                })
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
