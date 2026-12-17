package com.vezmo.checkout

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.evervault.sdk.Evervault
import java.net.URI
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// The new card fields (a business on Vezmo's new card stack): the card typed in the sheet, its number and security code
// encrypted on the phone by the card vault's own SDK at Pay, never kept or sent in the clear; Vezmo's server pays it.

// ── the card ──────────────────────────────────────────────────────────────────

/** A card's network, from its first digits (for its mark, its length and its security code's). */
internal enum class CardBrand(val mark: Mark?) {
    Visa(Mark.Visa),
    Mastercard(Mark.Mastercard),
    Amex(Mark.Amex),
    Discover(Mark.Discover),
    Other(null),
    ;

    val cvcLength get() = if (this == Amex) 4 else 3
    val maxDigits get() = if (this == Amex) 15 else 19

    fun validLength(n: Int) = when (this) {
        Visa -> n == 13 || n == 16 || n == 19
        Mastercard -> n == 16
        Amex -> n == 15
        Discover -> n in 16..19
        Other -> n in 12..19
    }

    companion object {
        fun of(digits: String): CardBrand {
            fun prefix(n: Int) = digits.take(n).toIntOrNull() ?: -1
            return when {
                digits.startsWith("4") -> Visa
                prefix(2) in 51..55 || (digits.length >= 4 && prefix(4) in 2221..2720) -> Mastercard
                digits.startsWith("34") || digits.startsWith("37") -> Amex
                digits.startsWith("6011") || digits.startsWith("65") || (digits.length >= 3 && prefix(3) in 644..649) -> Discover
                else -> Other
            }
        }
    }
}

/** The card checks the web checkout's card fields make, in its words. */
internal object CardCheck {
    const val NUMBER_INCOMPLETE = "Your card number is incomplete."
    const val NUMBER_INVALID = "Your card number is invalid."
    const val EXPIRY_INCOMPLETE = "Your card’s expiration date is incomplete."
    const val EXPIRY_PAST = "Your card’s expiration date is in the past."
    const val CVC_INCOMPLETE = "Your card’s security code is incomplete."

    fun digits(s: String) = s.filter { it in '0'..'9' }

    fun luhn(digits: String): Boolean {
        if (digits.isEmpty()) return false
        var sum = 0
        digits.reversed().forEachIndexed { i, c ->
            var d = c - '0'
            if (i % 2 == 1) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
        }
        return sum % 10 == 0
    }

    /** "4242424242424242" → "4242 4242 4242 4242" (American Express: 4 6 5). */
    fun formatNumber(raw: String): String {
        val d = digits(raw)
        val brand = CardBrand.of(d)
        val groups = if (brand == CardBrand.Amex) listOf(4, 6, 5) else listOf(4, 4, 4, 4, 3)
        var rest = d.take(brand.maxDigits)
        val out = mutableListOf<String>()
        for (g in groups) {
            if (rest.isEmpty()) break
            out += rest.take(g)
            rest = rest.drop(g)
        }
        return out.joinToString(" ")
    }

    /** "1228" → "12 / 28"; a first digit above 1 is a month on its own ("4" → "04"). */
    fun formatExpiry(raw: String): String {
        var d = digits(raw)
        if (d.length == 1 && d[0] > '1') d = "0$d"
        d = d.take(4)
        return if (d.length > 2) "${d.take(2)} / ${d.drop(2)}" else d
    }

    /** The month and the four-digit year, or null while incomplete or not a month. */
    fun expiry(text: String): Pair<Int, Int>? {
        val d = digits(text)
        if (d.length != 4) return null
        val month = d.take(2).toInt()
        if (month !in 1..12) return null
        return month to 2000 + d.drop(2).toInt()
    }

    fun expired(month: Int, year: Int, now: Calendar = Calendar.getInstance()): Boolean {
        val y = now.get(Calendar.YEAR)
        val m = now.get(Calendar.MONTH) + 1
        return year < y || (year == y && month < m)
    }

    /** What is wrong with the card, or null. */
    fun problem(number: String, expiry: String, cvc: String, now: Calendar = Calendar.getInstance()): String? {
        val d = digits(number)
        val brand = CardBrand.of(d)
        if (!brand.validLength(d.length)) return if (d.length < brand.maxDigits) NUMBER_INCOMPLETE else NUMBER_INVALID
        if (!luhn(d)) return NUMBER_INVALID
        val e = expiry(expiry) ?: return EXPIRY_INCOMPLETE
        if (expired(e.first, e.second, now)) return EXPIRY_PAST
        if (digits(cvc).length != brand.cvcLength) return CVC_INCOMPLETE
        return null
    }
}

/** The card and who pays, for one press of Pay. Its number and security code are dropped once encrypted; never printed. */
internal class VaultEntry(
    number: String,
    val expMonth: Int,
    val expYear: Int,
    cvc: String,
    val billing: VaultBilling,
) {
    var number = number
        private set
    var cvc = cvc
        private set
    val last4 = number.takeLast(4)
    val brand = CardBrand.of(number)

    /** The card in the clear is no longer needed (encrypted, or not sent). */
    fun wipe() {
        number = ""
        cvc = ""
    }

    override fun toString() = "VaultEntry(•••• $last4)"
}

// ── encryption ────────────────────────────────────────────────────────────────

/** Encrypts one card value for the card vault (an interface so the session's tests can answer it). */
internal interface CardEncrypter {
    suspend fun encrypt(value: String, ids: CardFieldIds): String
}

internal class NotEncrypted : Exception("not encrypted")

/** The card vault's own SDK, one instance per app id (the merchant's own use of the vault's shared instance untouched). */
internal class VaultEncrypter : CardEncrypter {
    private val instances = mutableMapOf<CardFieldIds, Evervault>()

    override suspend fun encrypt(value: String, ids: CardFieldIds): String {
        val vault = synchronized(instances) { instances.getOrPut(ids) { Evervault(ids.teamId, ids.appId) } }
        val out = vault.encrypt(value) as? String
        if (out == null || !out.startsWith("ev:")) throw NotEncrypted()
        return out
    }
}

/**
 * The dev stand-in for the card vault, mirroring the web checkout's `fakeCardEngineOn` (vezmo-user
 * `components/gateways/cardEngine.ts`). While the dev API's fakes are open it hands out the fakes' card fields (`teamId`
 * "team_fake"), and its fake vault takes only the shared test cards (API `fakes/test-cards.ts`), each as
 * `ev:test:<token>`; the vault's own SDK can't encrypt for those ids. Only against a dev API host. Anywhere else, and for
 * any other card number, it refuses, so nothing is sent. Never a card number or security code in the clear.
 */
internal class DevStandIn(private val host: String?) : CardEncrypter {
    override suspend fun encrypt(value: String, ids: CardFieldIds): String {
        if (ids.teamId != TEAM_ID || !isDevHost(host)) throw NotEncrypted()
        DEV_TEST_CARDS[value]?.let { return "ev:test:$it" }
        // A security code (3 or 4 digits): the fakes take any `ev:test:` one, so its digits never leave the phone.
        if (value.length in 3..4 && value.all { it in '0'..'9' }) return "ev:test:cvc"
        throw NotEncrypted()
    }

    companion object {
        const val TEAM_ID = "team_fake"

        fun isDevHost(host: String?): Boolean {
            val h = host?.lowercase() ?: return false
            return h in setOf("localhost", "127.0.0.1", "10.0.2.2") || h.endsWith(".dev.vezmo.com")
        }

        /** The host of an API base address, or null. */
        fun hostOf(apiBase: String): String? = runCatching { java.net.URI(apiBase).host }.getOrNull()
    }
}

/** The shared test cards (API `fakes/test-cards.ts`, as the web's stand-in): number → token. Dev only. */
private val DEV_TEST_CARDS = mapOf(
    "4242424242424242" to "visa_ok", "4000000000000002" to "visa_generic", "4000000000009995" to "visa_funds",
    "4000000000009987" to "visa_lost", "4000000000009979" to "visa_stolen", "4000000000000069" to "visa_expired",
    "4000000000000127" to "visa_cvc", "4000000000000119" to "visa_processing", "4100000000000019" to "visa_risk",
    "4000002760003184" to "visa_3ds", "4000008400001629" to "visa_3ds_then_lost", "4000000000003220" to "visa_auth_required",
    "4000000000000077" to "visa_timeout", "4000000000000085" to "visa_inflight", "4000000000000093" to "visa_late",
    "4000000000000150" to "visa_late_while_live", "4000000000000101" to "visa_5xx", "4000000000000135" to "relay_proxy_error",
    "4000000000000168" to "relay_proxy_error_charged", "4000000000000143" to "relay_timeout",
    "4000000000000176" to "whop_key_mismatch", "4000000000000184" to "whop_non_redirect_action",
    "4000002500003155" to "whop_3ds_full_page", "4000000000003063" to "sim_3ds_reject", "4000000000000192" to "sim_late_fees",
    "4000000000000200" to "whop_3ds_not_enrolled", "5555555555554444" to "mc_ok", "378282246310005" to "amex_ok",
)

// ── the bank's step ───────────────────────────────────────────────────────────

internal enum class BankStepOutcome {
    /** The bank's page sent the buyer back (Vezmo is asked how it went). */
    Done,

    /** The buyer closed it. */
    Closed,
}

/** Opens the bank's page (3D Secure). */
internal interface BankStepPort {
    suspend fun openBankStep(url: String, again: Boolean): BankStepOutcome

    fun closeBankStep()
}

/** A bank page the sheet shows while it is set (it survives the activity being recreated, with the session). */
internal class BankStepRequest(val url: String, val again: Boolean) {
    val outcome = CompletableDeferred<BankStepOutcome>()
}

/** The sheet's bank step: the session asks, the sheet draws [current] until it ends. */
internal class SheetBankStep : BankStepPort {
    private val _current = MutableStateFlow<BankStepRequest?>(null)
    val current: StateFlow<BankStepRequest?> = _current

    override suspend fun openBankStep(url: String, again: Boolean): BankStepOutcome {
        val request = BankStepRequest(url, again)
        _current.value = request
        try {
            return request.outcome.await()
        } finally {
            if (_current.value === request) _current.value = null
        }
    }

    override fun closeBankStep() {
        _current.value?.outcome?.complete(BankStepOutcome.Closed)
    }
}

/** Where a bank step ends: Vezmo's return page (`…/pay/return`). */
internal fun isBankStepReturn(url: String?): Boolean {
    val uri = url?.let { runCatching { URI(it) }.getOrNull() } ?: return false
    return uri.scheme?.lowercase() == "https" && (uri.path ?: "").trimEnd('/').endsWith("/pay/return")
}

/** The bank's page, full screen over the sheet: our bar (what it is, and Close), the page below. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun BankStepDialog(request: BankStepRequest) {
    val look = LocalLook.current
    val p = look.p
    Dialog(
        onDismissRequest = { request.outcome.complete(BankStepOutcome.Closed) },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false, decorFitsSystemWindows = false),
    ) {
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        Column(
            Modifier
                .fillMaxSize()
                // A dialog is its own window: its test tags are ids for UI tests too, as the sheet's are.
                .semantics { testTagsAsResourceId = true }
                .background(p.surface)
                .padding(top = top),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .topLine(p.line, hairline())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Txt("Confirm with your bank", 17f, p.ink, weight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                    Txt(
                        if (request.again) "Your bank asked to confirm this payment once more." else "Your bank wants to confirm this payment. Follow the steps below.",
                        13f,
                        p.ink3,
                        lineHeight = 17f,
                    )
                }
                Box(
                    Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(p.fill)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button) {
                            request.outcome.complete(BankStepOutcome.Closed)
                        }
                        .semantics { contentDescription = "Close" }
                        .testTag("vezmo-bank-step-close"),
                    contentAlignment = Alignment.Center,
                ) { Cross(p.ink2, 11.dp) }
            }
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("vezmo-bank-step"),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        // Pages that open a new window open here.
                        settings.setSupportMultipleWindows(false)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                                if (isBankStepReturn(req.url.toString())) {
                                    request.outcome.complete(BankStepOutcome.Done)
                                    return true
                                }
                                return false
                            }

                            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                                if (isBankStepReturn(url)) {
                                    view.stopLoading()
                                    request.outcome.complete(BankStepOutcome.Done)
                                }
                            }
                        }
                        loadUrl(request.url)
                    }
                },
                onRelease = { it.destroy() },
            )
        }
    }
}

// ── the form ──────────────────────────────────────────────────────────────────

/**
 * The card and who pays, as the buyer types them. Name, email, country and postal code are asked only when the session
 * doesn't have them, and the session's own are sent otherwise (a subscription's pay takes no fallback); a subscription
 * always asks country and postal code.
 */
internal class VaultFormState(config: CheckoutConfig, region: String? = Locale.getDefault().country) {
    val askName = config.customerName.isNullOrBlank()
    val askEmail = config.customerEmail.isNullOrBlank()
    val askAddress = config.subscription != null ||
        config.customerAddress?.country.isNullOrBlank() || config.customerAddress?.postalCode.isNullOrBlank()

    /** What the session already says about who pays. */
    private val known = VaultBilling(
        name = config.customerName?.trim()?.ifEmpty { null },
        email = config.customerEmail?.trim()?.ifEmpty { null },
        postalCode = config.customerAddress?.postalCode?.trim()?.ifEmpty { null },
        country = config.customerAddress?.country?.trim()?.uppercase()?.ifEmpty { null },
    )

    var number by mutableStateOf("")
        private set
    var expiry by mutableStateOf("")
        private set
    var cvc by mutableStateOf("")
        private set
    var name by mutableStateOf("")
        private set
    var email by mutableStateOf("")
        private set
    var country by mutableStateOf(
        config.customerAddress?.country?.trim()?.uppercase()?.ifEmpty { null } ?: (region?.uppercase()?.takeIf { it.length == 2 } ?: "US"),
    )
        private set
    var postalCode by mutableStateOf(config.customerAddress?.postalCode?.trim() ?: "")
        private set

    /** Pay was tapped once: show what's missing. */
    var tried by mutableStateOf(false)
        private set

    fun number(v: String) {
        number = CardCheck.formatNumber(v)
    }

    fun expiry(v: String) {
        expiry = CardCheck.formatExpiry(v)
    }

    fun cvc(v: String) {
        cvc = CardCheck.digits(v).take(4)
    }

    fun name(v: String) {
        name = v
    }

    fun email(v: String) {
        email = v
    }

    fun country(v: String) {
        country = v
    }

    fun postalCode(v: String) {
        postalCode = v
    }

    val brand get() = CardBrand.of(CardCheck.digits(number))

    fun problem(now: Calendar = Calendar.getInstance()): String? {
        CardCheck.problem(number, expiry, cvc, now)?.let { return it }
        if (askName && name.isBlank()) return "Enter your name."
        if (askEmail && !isEmail(email.trim())) return "Enter your email to pay."
        if (askAddress && (country.length != 2 || postalCode.isBlank())) return "Enter the card, the name on it, your country and postal code."
        return null
    }

    /** The card to pay with, or null (the problem shown) when something is missing. */
    fun submit(now: Calendar = Calendar.getInstance()): VaultEntry? {
        tried = true
        if (problem(now) != null) return null
        val (month, year) = CardCheck.expiry(expiry) ?: return null
        return VaultEntry(
            number = CardCheck.digits(number),
            expMonth = month,
            expYear = year,
            cvc = CardCheck.digits(cvc),
            // As long as Vezmo takes them.
            billing = VaultBilling(
                name = if (askName) name.trim().take(200) else known.name,
                email = if (askEmail) email.trim().take(254) else known.email,
                postalCode = if (askAddress) postalCode.trim().take(20) else known.postalCode,
                country = if (askAddress) country else known.country,
            ),
        )
    }
}

/** An email address as Vezmo takes one (so the buyer never sees the server's own check). */
internal fun isEmail(s: String) = Regex("^[A-Za-z0-9._%+'-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}$").matches(s)

private val COUNTRIES: List<Pair<String, String>> by lazy {
    Locale.getISOCountries()
        .map { it to Locale("", it).getDisplayCountry(Locale.getDefault()) }
        .sortedBy { it.second.lowercase(Locale.getDefault()) }
}

/** The card fields in the sheet: number, expiry and security code in one field group, then what the session lacks. */
@Composable
internal fun VaultCardForm(state: VaultFormState, busy: Boolean, error: String?, modifier: Modifier = Modifier) {
    val look = LocalLook.current
    val p = look.p
    val shown = (if (state.tried) state.problem() else null) ?: error
    val shape = RoundedCornerShape(look.radius)
    val hair = hairline()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Label("Card", Modifier.weight(1f))
                Row(
                    Modifier.semantics(mergeDescendants = true) { contentDescription = "Visa, Mastercard, American Express and Discover accepted" },
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BrandTile(Mark.Visa)
                    BrandTile(Mark.Mastercard)
                    BrandTile(Mark.Amex)
                    BrandTile(Mark.Discover)
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(p.field)
                    .border(1.dp, p.fieldLine, shape),
            ) {
                Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CardInput("Card number", "1234 1234 1234 1234", state.number, state::number, !busy, Modifier.weight(1f), "vezmo-card-number")
                    state.brand.mark?.let { BrandTile(it) }
                }
                Box(Modifier.fillMaxWidth().topLine(p.fieldLine, hair))
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    CardInput("Expiry date", "MM / YY", state.expiry, state::expiry, !busy, Modifier.weight(1f).padding(horizontal = 14.dp), "vezmo-card-expiry")
                    Box(Modifier.width(hair).fillMaxHeight().background(p.fieldLine))
                    CardInput("Security code", "CVC", state.cvc, state::cvc, !busy, Modifier.weight(1f).padding(horizontal = 14.dp), "vezmo-card-cvc")
                }
            }
        }
        if (state.askName || state.askEmail || state.askAddress) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Label("Billing details")
                if (state.askName) VaultField("Full name", state.name, state::name, "First and last name", !busy, capitalization = KeyboardCapitalization.Words)
                if (state.askEmail) VaultField("Email", state.email, state::email, "you@example.com", !busy, keyboard = KeyboardType.Email)
                if (state.askAddress) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CountryField(state.country, state::country, !busy, Modifier.weight(1f))
                        VaultField("Postal code", state.postalCode, state::postalCode, "Postal code", !busy, Modifier.weight(1f))
                    }
                }
            }
        }
        if (shown != null) Banner(shown)
    }
}

@Suppress("DEPRECATION")
@Composable
private fun inputStyle() = LocalLook.current.let { TextStyle(color = it.p.ink, fontSize = rnSp(16f), fontFamily = it.font, platformStyle = PlatformTextStyle(includeFontPadding = true)) }

/**
 * What a card input shows: the field as typed, or, when the form formatted it (the spaces, " / "), the formatted text
 * with the cursor after it, where the next digit is typed. Left where it was, the next digit landed before the inserted
 * space ("4242424242424242" became "4242 2424 4242 2424", G10 e2e).
 * ponytail: an edit in the middle that reformats puts the cursor at the end; map it through the digits if that matters.
 */
internal fun cardFieldShown(field: TextFieldValue, value: String): TextFieldValue =
    if (field.text == value) field else TextFieldValue(value, TextRange(value.length))

/** One card input: digits only, formatted as typed (never logged or kept outside the field). */
@Composable
private fun CardInput(label: String, placeholder: String, value: String, onChange: (String) -> Unit, enabled: Boolean, modifier: Modifier, tag: String) {
    val p = LocalLook.current.p
    var field by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    BasicTextField(
        value = cardFieldShown(field, value),
        onValueChange = {
            field = it
            onChange(it.text)
        },
        enabled = enabled,
        singleLine = true,
        textStyle = inputStyle(),
        cursorBrush = SolidColor(p.accent),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
        modifier = modifier
            .semantics { contentDescription = label }
            .testTag(tag),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 50.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Txt(placeholder, 16f, p.onDisabled, maxLines = 1)
                inner()
            }
        },
    )
}

@Composable
private fun VaultField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.None,
) {
    val look = LocalLook.current
    val p = look.p
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label(label)
        BasicTextField(
            value = value,
            onValueChange = onChange,
            enabled = enabled,
            singleLine = true,
            textStyle = inputStyle(),
            cursorBrush = SolidColor(p.accent),
            keyboardOptions = KeyboardOptions(capitalization = capitalization, keyboardType = keyboard, autoCorrectEnabled = false),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = label },
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .clip(RoundedCornerShape(look.radius))
                        .background(p.field)
                        .border(1.dp, p.fieldLine, RoundedCornerShape(look.radius))
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) Txt(placeholder, 16f, p.onDisabled, maxLines = 1)
                    inner()
                }
            },
        )
    }
}

/** The country, picked from the phone's own list of countries in its language. */
@Composable
private fun CountryField(code: String, onChange: (String) -> Unit, enabled: Boolean, modifier: Modifier) {
    val look = LocalLook.current
    val p = look.p
    var open by remember { mutableStateOf(false) }
    val name = Locale("", code).getDisplayCountry(Locale.getDefault()).ifEmpty { code }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label("Country")
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .clip(RoundedCornerShape(look.radius))
                .background(p.field)
                .border(1.dp, p.fieldLine, RoundedCornerShape(look.radius))
                .clickable(enabled = enabled, role = Role.Button) { open = true }
                .semantics { contentDescription = "Country, $name" }
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) { Txt(name, 16f, p.ink, maxLines = 1) }
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }) {
            val scroll = rememberScrollState()
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .clip(RoundedCornerShape(look.radius))
                    .background(p.surface)
                    .verticalScroll(scroll)
                    .padding(vertical = 8.dp),
            ) {
                COUNTRIES.forEach { (c, n) ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) {
                                onChange(c)
                                open = false
                            }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) { Txt(n, 15f, if (c == code) p.accent else p.ink, weight = if (c == code) FontWeight.SemiBold else FontWeight.Normal) }
                }
            }
        }
    }
}

