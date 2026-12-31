package com.example.ui.components

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.data.model.BillingCycle
import com.example.data.model.MembershipPlan
import com.example.data.model.PaymentSettings
import com.example.ui.theme.CardBorder
import com.example.ui.theme.CinemaAmber
import com.example.ui.theme.ElevatedSlate
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.LockedRose
import com.example.ui.theme.MoonlightSilver
import com.example.ui.theme.OffWhite
import com.example.ui.theme.OnAmber
import com.example.ui.theme.RaisedGraphite

@Composable
fun UpiQrPaymentDialog(
    plan: MembershipPlan,
    cycle: BillingCycle,
    paymentSettings: PaymentSettings,
    onSubmitPayment: (upiRefId: String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current

    val rawPrice = if (cycle == BillingCycle.MONTHLY) plan.monthlyPrice else plan.annualPrice
    val cycleLabel = if (cycle == BillingCycle.MONTHLY) "Monthly" else "Annual"
    val hasUpi = paymentSettings.hasUpiConfigured
    val needsApproval = paymentSettings.requireAdminApproval || !hasUpi
    val upiUri = remember(plan, cycle, paymentSettings, rawPrice, hasUpi) {
        if (!hasUpi) null else buildUpiPaymentUri(
            upiId = paymentSettings.upiId,
            payeeName = paymentSettings.payeeName,
            note = "All Crazy Hindi ${plan.displayName} ($cycleLabel)",
            amountRaw = rawPrice,
            currencyCode = paymentSettings.currencyCode
        )
    }

    var utrInput by remember { mutableStateOf("") }
    var utrError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ElevatedSlate,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.QrCode2,
                    contentDescription = null,
                    tint = CinemaAmber,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Buy ${plan.displayName} · $rawPrice",
                    style = MaterialTheme.typography.titleLarge,
                    color = CinemaAmber
                )
            }
        },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                if (hasUpi && upiUri != null) {
                    Text(
                        text = "$cycleLabel Membership · Scan QR with GPay, PhonePe, Paytm, or BHIM",
                        style = MaterialTheme.typography.bodySmall,
                        color = MoonlightSilver,
                        textAlign = TextAlign.Center
                    )

                    UpiQrCodeCard(
                        payload = upiUri.toString(),
                        contentDescription = "UPI QR code to pay $rawPrice to ${paymentSettings.payeeName}",
                        size = 188.dp,
                        modifier = Modifier.testTag("upi_qr_image")
                    )

                    Surface(
                        color = RaisedGraphite,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, CardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = paymentSettings.payeeName,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = OffWhite,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = paymentSettings.upiId,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CinemaAmber
                                )
                            }
                            IconButton(
                                onClick = {
                                    clipboardManager.setText(AnnotatedString(paymentSettings.upiId))
                                    Toast.makeText(context, "UPI ID copied", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.testTag("upi_copy_id_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy UPI ID",
                                    tint = MoonlightSilver,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    Button(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, upiUri)
                            runCatching { context.startActivity(intent) }
                                .onFailure {
                                    Toast.makeText(
                                        context,
                                        "No UPI app found. Scan the QR or pay to ${paymentSettings.upiId}.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CinemaAmber,
                            contentColor = OnAmber
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("upi_pay_intent_button")
                    ) {
                        Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Open UPI App (${paymentSettings.currencySymbol})")
                    }
                } else {
                    Surface(
                        color = CinemaAmber.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, CinemaAmber.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(14.dp)
                        ) {
                            Text(
                                text = "$cycleLabel Membership · $rawPrice",
                                style = MaterialTheme.typography.titleSmall,
                                color = CinemaAmber,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Enter your payment or UTR reference below to submit your Buy request to the Admin. Once verified, your membership & expiry date will appear in your Payment History.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OffWhite.copy(alpha = 0.9f)
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = utrInput,
                    onValueChange = {
                        utrInput = it
                        utrError = null
                    },
                    label = {
                        Text(
                            if (needsApproval) {
                                "Payment / UTR Ref ID *"
                            } else {
                                "UTR / Transaction Ref (optional)"
                            }
                        )
                    },
                    placeholder = { Text("e.g. 436210987654") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("upi_utr_input")
                )

                if (utrError != null) {
                    Text(
                        text = utrError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = LockedRose,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Text(
                    text = if (needsApproval) {
                        "Your Buy request is sent to the Admin for verification and expiry date assignment."
                    } else {
                        "Confirming records your purchase in Payment History and activates your membership."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MoonlightSilver,
                    textAlign = TextAlign.Center
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val clean = utrInput.trim()
                    if (needsApproval && clean.length < 4) {
                        utrError = "Enter your UTR / payment reference number (at least 4 characters)."
                        return@TextButton
                    }
                    onSubmitPayment(clean)
                },
                modifier = Modifier.testTag("upi_submit_payment_button")
            ) {
                Text(
                    text = if (needsApproval) "Submit Buy Request" else "Confirm & Buy",
                    color = EmeraldSuccess,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = MoonlightSilver)
            }
        }
    )
}
