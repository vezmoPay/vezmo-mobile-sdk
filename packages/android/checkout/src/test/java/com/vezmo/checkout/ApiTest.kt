package com.vezmo.checkout

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApiTest {
    private class Recorded(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

    private fun api(status: Int, body: String, calls: MutableList<Recorded> = mutableListOf()) =
        VezmoApi(
            "https://api.test/v1",
            { method, url, headers, b ->
                calls += Recorded(method, url, headers, b)
                VezmoApi.Response(status, body)
            },
            Dispatchers.Unconfined,
        )

    private suspend fun failure(block: suspend () -> Unit): VezmoApiError {
        try {
            block()
        } catch (e: VezmoApiError) {
            return e
        }
        fail("expected a VezmoApiError")
        throw IllegalStateException()
    }

    @Test
    fun `pays with the token, our integration and SDK header, and unwraps the data`() = runTest {
        val calls = mutableListOf<Recorded>()
        val res = api(200, """{"success":true,"data":{"state":"processing","paymentId":"p","clientSecret":null}}""", calls)
            .pay("tok/1", "ctoken_1", "o", "acme://vezmo")
        assertEquals("processing", res.state)
        assertEquals(null, res.clientSecret)
        val call = calls.single()
        assertEquals("https://api.test/v1/secure-payments/tok%2F1/pay", call.url)
        assertEquals("POST", call.method)
        assertTrue(call.headers["Vezmo-SDK"]!!.matches(Regex("""^android/\d+\.\d+\.\d+.*""")))
        val body = JSONObject(call.body!!)
        // No returnUrl: the confirmation token's own return link brings the buyer back into the sheet.
        assertEquals(setOf("confirmationToken", "integration", "localOffer"), body.keys().asSequence().toSet())
        assertEquals("ctoken_1", body.getString("confirmationToken"))
        assertEquals("android", body.getString("integration"))
        assertEquals("o", body.getString("localOffer"))
    }

    @Test
    fun `a Vezmo wrapper names itself in the SDK header`() = runTest {
        val calls = mutableListOf<Recorded>()
        val wrapped = VezmoApi(
            "https://api.test/v1",
            { method, url, headers, b ->
                calls += Recorded(method, url, headers, b)
                VezmoApi.Response(410, "{}")
            },
            Dispatchers.Unconfined,
            sdk = "flutter/0.1.0",
        )
        failure { wrapped.status("t") }
        assertEquals("flutter/0.1.0", calls.single().headers["Vezmo-SDK"])
    }

    @Test
    fun `turns failures into Vezmo's own codes and words`() = runTest {
        assertEquals(
            VezmoError.Code.Expired,
            failure { api(410, """{"message":"Secure-payments token has expired"}""").status("t") }.code,
        )
        val declined = failure { api(400, """{"message":"Your bank declined this card."}""").pay("t", "c", null, null) }
        assertEquals(VezmoError.Code.Declined, declined.code)
        assertEquals("Your bank declined this card.", declined.message)
        val priceChanged = failure {
            api(409, """{"message":"Price changed","errors":[{"code":"local_price_changed","message":"x"}]}""").pay("t", "c", null, null)
        }
        assertEquals("local_price_changed", priceChanged.reason)
        assertEquals(VezmoError.Code.Unknown, priceChanged.code)
        val unregistered = failure {
            api(
                400,
                """{"message":"Register acme://vezmo for this business.","errors":[{"code":"return_url_not_registered","message":"Register acme://vezmo for this business."}]}""",
            ).pay("t", "c", null, null)
        }
        assertEquals(VezmoError.Code.Config, unregistered.code)
        assertEquals("Register acme://vezmo for this business.", unregistered.message)
        val unavailable = failure {
            api(400, """{"errors":[{"code":"method_unavailable","message":"This way to pay is not available."}]}""")
                .subscriptionPay("t", "c", null)
        }
        assertEquals(VezmoError.Code.NotAvailable, unavailable.code)
        assertEquals("This way to pay is not available.", unavailable.message)
        assertEquals(
            VezmoError.Code.AlreadyPaid,
            failure { api(409, """{"errors":[{"code":"already_paid","message":"This payment has already been made."}]}""").status("t") }.code,
        )
        // A conflict is "already paid" only when Vezmo says so: never a payment in progress, a changed checkout or no code.
        for (body in listOf(
            """{"errors":[{"code":"payment_in_progress","message":"This payment is already being processed. Please wait a moment."}]}""",
            """{"errors":[{"code":"card_engine_changed","message":"Reload this page and try again."}]}""",
            "{}",
        )) {
            assertEquals(VezmoError.Code.Unknown, failure { api(409, body).status("t") }.code)
        }
        assertEquals(VezmoError.Code.Config, failure { api(404, "not json").status("t") }.code)
        val offline = VezmoApi("https://api.test/v1", { _, _, _, _ -> throw IOException("x") }, Dispatchers.Unconfined)
        assertEquals(VezmoError.Code.Network, failure { offline.status("t") }.code)
    }

    @Test
    fun `a merchant-of-record session - JSON nulls stay null, never the text null`() = runTest {
        val config = api(
            200,
            """{"success":true,"data":{"publishableKey":"pk_test_x","connectedAccountId":null,"livemode":false,
            "amountMinor":4900,"currency":"USD","title":"Order","merchantName":null,"enabledMethods":{"card":true},
            "customerName":null,"customerEmail":"","theme":null,"paymentId":"pay_1",
            "localOffer":{"currency":"INR","amountMinor":420000,"rate":85.7,"country":null,"methods":["upi"],"token":"o"},
            "appReturnUrl":null}}""",
        ).checkout("tok")
        assertEquals(null, config.connectedAccountId)
        assertEquals(null, config.merchantName)
        assertEquals(null, config.customerName)
        assertEquals(null, config.customerEmail)
        assertEquals(null, config.theme)
        assertEquals(null, config.localOffer!!.country)
        val intent = api(200, """{"success":true,"data":{"id":"pi_1","clientSecret":"pi_1_secret_x","connectedAccountId":null,"livemode":false}}""")
            .intent("tok", null)
        assertEquals(null, intent.connectedAccountId)
        val paid = api(200, """{"success":true,"data":{"state":"succeeded","paymentId":"p","transactionId":null,"clientSecret":null,"method":{"type":"card","brand":null,"last4":null,"wallet":null}}}""")
            .pay("tok", "c", null, null)
        assertEquals(null, paid.transactionId)
        assertEquals(PaidMethod("card", null, null, null), paid.method)
    }

    @Test
    fun `reads the checkout session and sends no body to load it`() = runTest {
        val calls = mutableListOf<Recorded>()
        val json = """{"success":true,"data":{"publishableKey":"pk_test_x","connectedAccountId":null,"livemode":false,
            "amount":49,"amountMinor":4900,"currency":"usd","title":"Order","merchantName":"Acme",
            "enabledMethods":{"card":true,"klarna":false,"googlePay":true},"customerName":null,"customerEmail":null,
            "theme":null,"paymentId":"pay_1","localOffer":null,"appReturnUrl":null}}"""
        val config = api(200, json, calls).checkout("tok")
        assertEquals("https://api.test/v1/secure-payments/tok/checkout?redirectMethods=1", calls.single().url)
        assertEquals(null, calls.single().body)
        assertEquals(null, config.connectedAccountId)
        assertEquals(null, config.customerName)
        assertEquals(setOf("card", "googlePay"), config.enabledMethods)
        assertEquals(4900L, config.amountMinor)
        // A server that doesn't say which country processes the payment.
        assertEquals(null, config.processingCountry)
        val withCountry = api(200, json.replace("\"appReturnUrl\":null", "\"appReturnUrl\":null,\"processingCountry\":\"AE\"")).checkout("tok")
        assertEquals("AE", withCountry.processingCountry)
    }

    // ── the new card fields ──
    @Test
    fun `the SDK header says this build draws the new card fields`() = runTest {
        val calls = mutableListOf<Recorded>()
        api(200, """{"data":{"state":"processing","routedPaymentId":"rp_1"}}""", calls).confirmVault("t", "rp_1", false)
        assertEquals("android/0.2.0", calls.single().headers["Vezmo-SDK"])
        assertEquals(mapOf("routedPaymentId" to "rp_1", "integration" to "android"), JSONObject(calls.single().body!!).asMap())
    }

    @Test
    fun `pays the encrypted card with who pays and the press id`() = runTest {
        val calls = mutableListOf<Recorded>()
        val a = api(
            201,
            """{"success":true,"data":{"state":"requires_action","routedPaymentId":"rp_1","nextAction":{"type":"bank_step","url":"https://bank.example/3ds?x=1","inline":true,"frameMaxWidth":null}}}""",
            calls,
        ).payVault(
            "tok",
            VaultCard("ev:test:num", "ev:test:cvc", 12, 2030),
            VaultBilling(name = "Avery Example", postalCode = "10001", country = "US"),
            "5e0b8c1e-0000-4000-8000-000000000001",
            false,
        )
        assertEquals("requires_action", a.state)
        assertEquals(NextAction("bank_step", "https://bank.example/3ds?x=1"), a.nextAction)
        val call = calls.single()
        assertEquals("https://api.test/v1/secure-payments/tok/pay", call.url)
        val body = JSONObject(call.body!!)
        assertEquals(setOf("integration", "card", "billing", "clientRequestId"), body.keys().asSequence().toSet())
        assertEquals("android", body.getString("integration"))
        assertEquals(mapOf("number" to "ev:test:num", "cvc" to "ev:test:cvc", "expMonth" to 12, "expYear" to 2030), body.getJSONObject("card").asMap())
        assertEquals(mapOf("name" to "Avery Example", "postalCode" to "10001", "country" to "US"), body.getJSONObject("billing").asMap())
        assertEquals("5e0b8c1e-0000-4000-8000-000000000001", body.getString("clientRequestId"))
    }

    @Test
    fun `a subscription pays and confirms on its own routes`() = runTest {
        val calls = mutableListOf<Recorded>()
        val paid = api(201, """{"data":{"state":"succeeded","routedPaymentId":"rp_2","paymentId":null,"transactionId":null,"payment":{"status":"trialing","subscriptionRef":"SUB-1"}}}""", calls)
        val a = paid.payVault("s", VaultCard("ev:test:n", "ev:test:c", 1, 2031), VaultBilling(), "id", true)
        assertEquals("trialing", a.subscriptionStatus)
        assertEquals("SUB-1", a.subscriptionRef)
        assertEquals("https://api.test/v1/subscription-checkout/s/pay", calls.last().url)
        paid.confirmVault("s", "rp_2", true)
        assertEquals("https://api.test/v1/subscription-checkout/s/confirm", calls.last().url)
        assertEquals(mapOf("routedPaymentId" to "rp_2"), JSONObject(calls.last().body!!).asMap())
    }

    @Test
    fun `reads the new card fields from the checkout`() {
        val vault = CheckoutConfig.from(
            JSONObject(
                """{"publishableKey":null,"livemode":false,"amountMinor":1500,"currency":"USD","paymentId":"p","cardEngine":"vault","cardFields":{"teamId":"team_fake","appId":"app_fake_test"},"wallets":[],"customerAddress":{"line1":null,"postalCode":"10001","country":"US"}}""",
            ),
        )
        assertTrue(vault.vault)
        assertEquals("", vault.publishableKey)
        assertEquals(CardFieldIds("team_fake", "app_fake_test"), vault.cardFields)
        assertEquals(CustomerAddress("10001", "US"), vault.customerAddress)
        val legacy = CheckoutConfig.from(JSONObject("""{"publishableKey":"pk","livemode":false,"amountMinor":1,"currency":"USD","paymentId":"p","cardEngine":"legacy"}"""))
        assertEquals(false, legacy.vault)
    }
}

/** A JSON object's fields (Android's org.json on the test classpath has no toMap). */
private fun JSONObject.asMap(): Map<String, Any?> = keys().asSequence().associateWith { get(it) }
