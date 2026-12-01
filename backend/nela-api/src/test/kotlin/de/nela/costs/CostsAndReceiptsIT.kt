package de.nela.costs

import de.erika.invoicecore.model.Address
import de.erika.invoicecore.model.Buyer
import de.erika.invoicecore.model.Contact
import de.erika.invoicecore.model.CreditTransfer
import de.erika.invoicecore.model.Delivery
import de.erika.invoicecore.model.Identifier
import de.erika.invoicecore.model.Invoice
import de.erika.invoicecore.model.InvoiceLine
import de.erika.invoicecore.model.Item
import de.erika.invoicecore.model.PaymentInstructions
import de.erika.invoicecore.model.Period
import de.erika.invoicecore.model.PriceDetails
import de.erika.invoicecore.model.Seller
import de.erika.invoicecore.write.InvoiceWriter
import de.erika.invoicecore.write.OutputFormat
import de.nela.calc.StatementEngine
import de.nela.calc.model.Property
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.Tenancy
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.time.DateRange
import de.nela.platform.tenancy.TenantContext
import de.nela.support.ApiIntegrationTest
import de.nela.support.Response
import de.nela.support.TestClient
import de.nela.support.items
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Build plan Stage 5 exit gate: all 17 BetrKV items with explanations (CE-01); an XRechnung pre-fills
 * amount, date and supplier (CE-02); only the passable part is allocated (CE-03); a July–June invoice
 * is spread into a calendar-year statement (CE-04); a repair invoice gets the "not passable" hint
 * (CE-06); EICAR is rejected by the virus scan. Plus locking, validation and account isolation.
 */
class CostsAndReceiptsIT : ApiIntegrationTest() {
    @Autowired
    lateinit var costInputs: CostInputs

    @Autowired
    lateinit var tenant: TenantContext

    private val http = HttpClient.newHttpClient()

    private fun TestClient.property(): String {
        val created =
            create(
                "/api/v1/properties",
                mapOf("street" to "Lindenstraße 5", "postalCode" to "04109", "city" to "Leipzig", "totalLivingArea" to "100.00"),
            )
        assertEquals(201, created.status, created.toString())
        return created.tree.path("id").asString()
    }

    private fun TestClient.period(
        propertyId: String,
        from: String = "2027-01-01",
        to: String = "2027-12-31",
    ): Response = create("/api/v1/properties/$propertyId/periods", mapOf("dateFrom" to from, "dateTo" to to))

    private fun TestClient.newPeriod(): String {
        val p = period(property())
        assertEquals(201, p.status, p.toString())
        return p.tree.path("id").asString()
    }

    private fun cost(
        category: String,
        amount: String,
        passable: String = amount,
        labour: String = "0.00",
        extra: Map<String, Any> = emptyMap(),
    ) = mapOf(
        "category" to category,
        "description" to "$category 2027",
        "amount" to amount,
        "passableAmount" to passable,
        "labourAmount" to labour,
        "key" to mapOf("type" to "LIVING_AREA"),
    ) + extra

    private fun accountId(client: TestClient): UUID =
        UUID.fromString(
            client
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("id")
                .asString(),
        )

    private fun <T> inAccount(
        accountId: UUID,
        block: () -> T,
    ): T =
        tx.execute {
            tenant.enterAccount(accountId)
            block()
        }!!

    @Test
    fun `the 17 BetrKV items are offered with plain-language explanations`() {
        val owner = accounts.owner("ce01").client
        val period = owner.newPeriod()
        val categories = owner.get("/api/v1/periods/$period/cost-categories").tree.items()

        val numbers = categories.mapNotNull { it.path("betrKvNumber").takeIf { n -> !n.isMissingNode }?.asInt() }.toSet()
        assertEquals((1..17).toSet(), numbers)
        assertTrue(categories.all { it.path("label").asString().isNotBlank() && it.path("explanation").asString().length > 20 })
        val byName = categories.associateBy { it.path("category").asString() }
        assertEquals(true, byName.getValue("WASSERVERSORGUNG").path("passable").asBoolean())
        assertEquals(false, byName.getValue("INSTANDHALTUNG").path("passable").asBoolean())
    }

    @Test
    fun `a period gets its rule set from the end date, and impossible periods are refused`() {
        val owner = accounts.owner("periods").client
        val property = owner.property()

        val y2027 = owner.period(property)
        assertEquals(201, y2027.status, y2027.toString())
        assertEquals("2027.1.0", y2027.tree.path("ruleSetVersion").asString())
        assertEquals("DRAFT", y2027.tree.path("state").asString())
        assertEquals("2028-12-31", y2027.tree.path("statementDue").asString())

        val split = owner.period(property, "2025-07-01", "2026-06-30")
        assertEquals("2026.1.0", split.tree.path("ruleSetVersion").asString())

        assertEquals("NO_RULE_SET", owner.period(property, "2029-01-01", "2029-12-31").code)
        assertEquals("PERIOD_OVERLAP", owner.period(property, "2027-06-01", "2027-06-30").code)
        assertEquals("PERIOD_TOO_LONG", owner.period(owner.property(), "2026-12-01", "2027-12-31").code)
        assertEquals("PERIOD_ENDS_BEFORE_START", owner.period(owner.property(), "2027-12-31", "2027-01-01").code)

        assertEquals(
            listOf("2027-01-01", "2025-07-01"),
            owner
                .get("/api/v1/properties/$property/periods")
                .tree
                .items()
                .map { it.path("dateFrom").asString() },
        )
        assertEquals(
            listOf("2026.1.0", "2027.1.0", "2028.1.0"),
            owner
                .get("/api/v1/rule-sets")
                .tree
                .items()
                .map { it.path("version").asString() },
        )
    }

    @Test
    fun `costs are checked while typing and repairs or other costs get a hint`() {
        val owner = accounts.owner("ce06").client
        val period = owner.newPeriod()

        val janitor =
            owner.create(
                "/api/v1/periods/$period/costs",
                cost(
                    "HAUSWART",
                    "1000.00",
                    "700.00",
                    "600.00",
                    mapOf("labourType" to "HOUSEHOLD_SERVICES", "supplier" to "Hausmeister Kühn"),
                ),
            )
        assertEquals(201, janitor.status, janitor.toString())
        assertEquals("700.00", janitor.tree.path("passableAmount").asString())
        assertEquals(0, janitor.tree.path("hints").size())

        val repair = owner.create("/api/v1/periods/$period/costs", cost("INSTANDHALTUNG", "480.00"))
        val hint =
            repair.tree
                .path("hints")
                .items()
                .single()
        assertEquals("COST_NOT_PASSABLE", hint.path("code").asString())
        assertEquals("BR-04", hint.path("rule").asString())
        assertTrue(hint.path("message").asString().contains("Vermieter"), hint.toString())

        val other = owner.create("/api/v1/periods/$period/costs", cost("SONSTIGE", "120.00"))
        assertEquals(
            "COST_OTHER_MUST_BE_NAMED",
            other.tree
                .path("hints")
                .items()
                .single()
                .path("code")
                .asString(),
        )

        val costs = "/api/v1/periods/$period/costs"
        assertEquals("COST_PASSABLE_EXCEEDS_AMOUNT", owner.create(costs, cost("HAUSWART", "100.00", "150.00")).code)
        assertEquals("COST_LABOUR_EXCEEDS_PASSABLE", owner.create(costs, cost("HAUSWART", "100.00", "50.00", "60.00")).code)
        assertEquals("COST_LABOUR_TYPE_REQUIRED", owner.create(costs, cost("HAUSWART", "100.00", "100.00", "60.00")).code)
        assertEquals(
            "COST_BILLING_PERIOD_INCOMPLETE",
            owner.create(costs, cost("WASSERVERSORGUNG", "100.00", extra = mapOf("billedFrom" to "2026-07-01"))).code,
        )
        assertEquals(
            "COST_OUTSIDE_PERIOD",
            owner
                .create(
                    costs,
                    cost("WASSERVERSORGUNG", "100.00", extra = mapOf("billedFrom" to "2025-01-01", "billedTo" to "2025-12-31")),
                ).code,
        )
        assertEquals(
            "KEY_NAME_REQUIRED",
            owner.create(costs, cost("GARTENPFLEGE", "100.00") + ("key" to mapOf("type" to "CUSTOM"))).code,
        )
        assertEquals(3, owner.get(costs).tree.size())

        // Edit with ETag; a stale ETag is refused.
        val id = janitor.tree.path("id").asString()
        val etag = janitor.header("ETag")
        val changed = owner.patch("/api/v1/costs/$id", cost("HAUSWART", "1000.00", "800.00", "0.00"), etag)
        assertEquals(200, changed.status, changed.toString())
        assertEquals(412, owner.patch("/api/v1/costs/$id", cost("HAUSWART", "1.00"), etag).status)
        assertEquals(204, owner.delete("/api/v1/costs/${other.tree.path("id").asString()}").status)
    }

    @Test
    fun `only the passable part is allocated, and a July-June invoice is spread into the calendar year`() {
        val signed = accounts.owner("ce03")
        val owner = signed.client
        val period = owner.newPeriod()
        owner.create(
            "/api/v1/periods/$period/costs",
            cost("HAUSWART", "1000.00", "700.00", "600.00", mapOf("labourType" to "HOUSEHOLD_SERVICES")),
        )
        owner.create(
            "/api/v1/periods/$period/costs",
            cost("VERSICHERUNG", "730.00", extra = mapOf("billedFrom" to "2026-07-01", "billedTo" to "2027-06-30")),
        )

        val costs = inAccount(accountId(owner)) { costInputs.forPeriod(UUID.fromString(period)) }
        val range = DateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31))
        val result =
            StatementEngine.create().calculate(
                de.nela.calc.model.PeriodInput(
                    property = Property(BigDecimal("100")),
                    units = listOf(RentalUnit(UnitId("u1"), "EG", BigDecimal("100"))),
                    tenancies = listOf(Tenancy(TenancyId("t1"), UnitId("u1"), listOf("Mieter"), LocalDate.of(2027, 1, 1))),
                    costs = costs,
                    period = range,
                ),
                NelaRuleSets.all.forPeriod(range),
            )
        val lines =
            result.statements
                .single()
                .lines
                .associateBy { it.category.name }
        // CE-03: 700 of 1000 are passable; the tenant (whole house, whole year) carries exactly those.
        assertEquals(BigDecimal("700.00"), lines.getValue("HAUSWART").itemTotal.setScale(2, RoundingMode.HALF_UP))
        assertEquals(BigDecimal("300.00"), result.landlordSummary.nonPassable.setScale(2, RoundingMode.HALF_UP))
        // CE-04: 1 Jul 2026 – 30 Jun 2027 is 365 days, 181 of them in 2027: 730 × 181 / 365 = 362.00.
        assertEquals(BigDecimal("362.00"), lines.getValue("VERSICHERUNG").itemTotal.setScale(2, RoundingMode.HALF_UP))
    }

    @Test
    fun `an XRechnung pre-fills supplier, amount, date and billing period, and the file can be downloaded`() {
        val owner = accounts.owner("ce02").client
        val xml = InvoiceWriter.write(waterInvoice(), OutputFormat.XRECHNUNG_CII)

        val receipt = owner.upload("wasser-2027.xml", "application/xml", xml)
        assertEquals("READY", receipt.path("state").asString(), receipt.toString())
        val prefill = receipt.path("prefill")
        assertEquals("XRECHNUNG_CII", prefill.path("format").asString())
        assertEquals("Leipziger Wasserwerke GmbH", prefill.path("supplier").asString())
        assertEquals("WV-2027-4711", prefill.path("invoiceNumber").asString())
        assertEquals("2028-01-15", prefill.path("issueDate").asString())
        // 1 000.00 net at 7 % VAT.
        assertEquals("1070.00", prefill.path("amount").asString())
        assertEquals("2027-01-01", prefill.path("billedFrom").asString())
        assertEquals("2027-12-31", prefill.path("billedTo").asString())
        assertEquals("WASSERVERSORGUNG", prefill.path("suggestedCategory").asString())

        val id = receipt.path("id").asString()
        val download = owner.get("/api/v1/receipts/$id/file")
        assertEquals(303, download.status, download.toString())
        val file =
            http.send(
                HttpRequest.newBuilder(URI.create(download.header("Location")!!)).build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
        assertTrue(file.body().contentEquals(xml))

        // The same file again is flagged as a duplicate of the first.
        val again = owner.upload("kopie.xml", "application/xml", xml)
        assertEquals(id, again.path("duplicateOf").asString())

        // A cost refers to its receipt.
        val period = owner.newPeriod()
        val withReceipt =
            owner.create(
                "/api/v1/periods/$period/costs",
                cost("WASSERVERSORGUNG", "1070.00", extra = mapOf("receiptId" to id)),
            )
        assertEquals(id, withReceipt.tree.path("receiptId").asString())
    }

    @Test
    fun `a photo is stored without pre-fill, and a file that isn't what it claims is rejected`() {
        val owner = accounts.owner("photo").client
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64) { it.toByte() }
        val photo = owner.upload("beleg.png", "image/png", png)
        assertEquals("READY", photo.path("state").asString())
        assertTrue(photo.path("prefill").isMissingNode)

        val fake = owner.upload("rechnung.pdf", "application/pdf", "nur Text".toByteArray())
        assertEquals("REJECTED", fake.path("state").asString())
        assertEquals("UNSUPPORTED_TYPE", fake.path("reason").asString())
    }

    @Test
    fun `the EICAR test file is rejected by the virus scan and never stored`() {
        val owner = accounts.owner("eicar").client
        // Assembled at run time, so the source file itself doesn't trip virus scanners.
        val eicar = listOf("X5O!P%@AP[4\\PZX54(P^)7CC)7}", "\$EICAR-STANDARD-ANTIVIRUS", "-TEST-FILE!\$H+H*").joinToString("")
        val receipt = owner.upload("rechnung.pdf", "application/pdf", eicar.toByteArray(Charsets.US_ASCII))
        assertEquals("REJECTED", receipt.path("state").asString(), receipt.toString())
        assertEquals("INFECTED", receipt.path("reason").asString())
        assertEquals("RECEIPT_NOT_READY", owner.get("/api/v1/receipts/${receipt.path("id").asString()}/file").code)
        val stored =
            inAccount(accountId(owner)) {
                jdbc
                    .sql("SELECT storage_key FROM receipt WHERE id = :id")
                    .param("id", UUID.fromString(receipt.path("id").asString()))
                    .query(String::class.java)
                    .optional()
            }
        assertTrue(stored.isEmpty, "an infected file has no storage key")
    }

    @Test
    fun `completing before the file arrived is refused, and an upload can't be started twice`() {
        val owner = accounts.owner("upl").client
        val key = UUID.randomUUID().toString()
        val body = mapOf("fileName" to "a.pdf", "size" to 10, "contentType" to "application/pdf")
        val first = owner.create("/api/v1/receipts", body, key)
        val second = owner.create("/api/v1/receipts", body, key)
        assertEquals(first.tree.path("receipt").path("id"), second.tree.path("receipt").path("id"))
        val id =
            first.tree
                .path("receipt")
                .path("id")
                .asString()
        assertEquals("RECEIPT_FILE_MISSING", owner.post("/api/v1/receipts/$id/complete").code)
        assertEquals(
            "AWAITING_FILE",
            owner
                .get("/api/v1/receipts/$id")
                .tree
                .path("state")
                .asString(),
        )
        assertEquals(400, owner.create("/api/v1/receipts", body + ("contentType" to "application/zip")).status)
    }

    @Test
    fun `a finalised period's costs are locked`() {
        val owner = accounts.owner("lock").client
        val period = owner.newPeriod()
        val created = owner.create("/api/v1/periods/$period/costs", cost("GRUNDSTEUER", "400.00"))
        inAccount(accountId(owner)) {
            jdbc.sql("UPDATE period SET state = 'FINAL' WHERE id = :id").param("id", UUID.fromString(period)).update()
        }
        assertEquals("PERIOD_NOT_DRAFT", owner.create("/api/v1/periods/$period/costs", cost("GRUNDSTEUER", "1.00")).code)
        val id = created.tree.path("id").asString()
        assertEquals("PERIOD_NOT_DRAFT", owner.patch("/api/v1/costs/$id", cost("GRUNDSTEUER", "1.00"), created.header("ETag")).code)
        assertEquals("PERIOD_NOT_DRAFT", owner.delete("/api/v1/costs/$id").code)
    }

    @Test
    fun `another account sees none of it`() {
        val owner = accounts.owner("iso-a").client
        val period = owner.newPeriod()
        val cost =
            owner
                .create("/api/v1/periods/$period/costs", cost("GRUNDSTEUER", "400.00"))
                .tree
                .path("id")
                .asString()
        val receipt = owner.create("/api/v1/receipts", mapOf("fileName" to "a.pdf", "size" to 10, "contentType" to "application/pdf"))
        val receiptId =
            receipt.tree
                .path("receipt")
                .path("id")
                .asString()

        val other = accounts.owner("iso-b").client
        assertEquals(404, other.get("/api/v1/periods/$period").status)
        assertEquals(404, other.get("/api/v1/periods/$period/costs").status)
        assertEquals(404, other.get("/api/v1/costs/$cost").status)
        assertEquals(404, other.get("/api/v1/receipts/$receiptId").status)
        assertEquals(404, other.create("/api/v1/periods/$period/costs", cost("GRUNDSTEUER", "1.00")).status)
        // A receipt of another account can't be attached either.
        val ownPeriod = other.newPeriod()
        assertEquals(
            "RECEIPT_NOT_FOUND",
            other.create("/api/v1/periods/$ownPeriod/costs", cost("GRUNDSTEUER", "1.00", extra = mapOf("receiptId" to receiptId))).code,
        )
    }

    /** Uploads like the browser: start, PUT to the pre-signed link, complete, wait for the worker. */
    private fun TestClient.upload(
        fileName: String,
        contentType: String,
        bytes: ByteArray,
    ): JsonNode {
        val started = create("/api/v1/receipts", mapOf("fileName" to fileName, "size" to bytes.size, "contentType" to contentType))
        assertEquals(201, started.status, started.toString())
        val put = HttpRequest.newBuilder(URI.create(started.tree.path("uploadUrl").asString()))
        started.tree
            .path("uploadHeaders")
            .properties()
            .forEach { (k, v) -> put.header(k, v.asString()) }
        val stored = http.send(put.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, stored.statusCode(), stored.body())
        val id =
            started.tree
                .path("receipt")
                .path("id")
                .asString()
        assertEquals(200, post("/api/v1/receipts/$id/complete").status)
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            val receipt = get("/api/v1/receipts/$id").tree
            if (receipt.path("state").asString() in setOf("READY", "REJECTED")) return receipt
            Thread.sleep(200)
        }
        throw AssertionError("receipt $id was not processed in time")
    }

    private fun waterInvoice(): Invoice =
        Invoice(
            number = "WV-2027-4711",
            issueDate = LocalDate.of(2028, 1, 15),
            typeCode = Invoice.TYPE_COMMERCIAL_INVOICE,
            currency = "EUR",
            dueDate = LocalDate.of(2028, 2, 15),
            buyerReference = "KD-88231",
            seller =
                Seller(
                    name = "Leipziger Wasserwerke GmbH",
                    vatId = "DE811111111",
                    electronicAddress = Identifier("rechnung@wasser.example", "EM"),
                    address = Address(line1 = "Wasserweg 1", postCode = "04109", city = "Leipzig", countryCode = "DE"),
                    contact = Contact("Kundenservice", "+49 341 000000", "service@wasser.example"),
                ),
            buyer =
                Buyer(
                    name = "Vermieterin Muster",
                    electronicAddress = Identifier("vermieter@example.org", "EM"),
                    address = Address(line1 = "Lindenstraße 5", postCode = "04109", city = "Leipzig", countryCode = "DE"),
                ),
            delivery = Delivery(invoicingPeriod = Period(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31))),
            paymentInstructions =
                PaymentInstructions(
                    meansTypeCode = "58",
                    creditTransfers = listOf(CreditTransfer("DE02120300000000202051", "Leipziger Wasserwerke GmbH", null)),
                ),
            lines =
                listOf(
                    InvoiceLine(
                        id = "1",
                        quantity = BigDecimal.ONE,
                        unitCode = "C62",
                        price = PriceDetails(netPrice = BigDecimal("1000.00")),
                        vatCategoryCode = "S",
                        vatRate = BigDecimal("7"),
                        item = Item(name = "Trinkwasser 2027"),
                    ),
                ),
        )
}
