package com.server.studio27.services;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    // RSD (currency 941) and EUR (978) both use a 2-decimal minor unit
    // (para / cent). TotalAmount MUST be sent as an integer in that minor
    // unit, per the gateway's "N1..12" numeric-only format — no decimal
    // point is allowed on the wire.
    private static final int MINOR_UNIT_FACTOR = 100;

    private final String merchantId;
    private final String terminalId;
    private final String currencyId;
    private final String privateKeyPath;
    private final String bankPublicKeyPath;
    private final String gatewayUrl;
    private final String locale;
    private final String signatureAlgorithm;

    private final ResourceLoader resourceLoader;
    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final PopustService popustService;

    public PaymentService(
            @Value("${payment.merchant-id}") String merchantId,
            @Value("${payment.terminal-id}") String terminalId,
            @Value("${payment.currency-id}") String currencyId,
            @Value("${payment.private-key}") String privateKeyPath,
            @Value("${payment.bank-public-key}") String bankPublicKeyPath,
            @Value("${payment.gateway-url}") String gatewayUrl,
            @Value("${payment.locale:rs}") String locale,
            @Value("${payment.signature-algorithm:SHA256withRSA}") String signatureAlgorithm,
            ResourceLoader resourceLoader,
            NamedParameterJdbcTemplate jdbcTemplate,
            PopustService popustService
    ) {
        this.popustService = popustService;
        this.merchantId = merchantId;
        this.terminalId = terminalId;
        this.currencyId = currencyId;
        this.privateKeyPath = privateKeyPath;
        this.bankPublicKeyPath = bankPublicKeyPath;
        this.gatewayUrl = gatewayUrl;
        this.locale = locale == null ? "rs" : locale.toLowerCase(Locale.ROOT);
        this.signatureAlgorithm = signatureAlgorithm == null ? "SHA256withRSA" : signatureAlgorithm;
        this.resourceLoader = resourceLoader;
        this.jdbcTemplate = jdbcTemplate;
    }

    public String createPaymentForm(
            String orderId,
            Long studentId,
            List<Long> courseIds,
            BigDecimal totalAmount
    ) throws Exception {
        return createPaymentForm(orderId, studentId, courseIds, totalAmount, Map.of());
    }

    // paketi: kursId -> paketId za kurseve kupljene u paketu (npr. "Online + Review")
    public String createPaymentForm(
            String orderId,
            Long studentId,
            List<Long> courseIds,
            BigDecimal totalAmount,
            Map<Long, Long> paketi
    ) throws Exception {

        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("OrderID je obavezan.");
        }
        if (studentId == null) {
            throw new IllegalArgumentException("StudentID je obavezan.");
        }
        if (courseIds == null || courseIds.isEmpty()) {
            throw new IllegalArgumentException("Korpa je prazna.");
        }
        if (totalAmount == null || totalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Iznos mora biti pozitivan i veći od nule.");
        }

        String wireAmount = toMinorUnits(totalAmount);
        String purchaseTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyMMddHHmmss"));
        String delay = "0";

        String signature = generateSignature(purchaseTime, orderId, delay, currencyId, wireAmount);

        System.out.println("[PaymentService][DEBUG] Slanje ka banci -> MerchantID=" + merchantId
                + " TerminalID=" + terminalId
                + " OrderID=" + orderId
                + " Delay=" + delay
                + " Currency=" + currencyId
                + " TotalAmount(wire)=" + wireAmount
                + " PurchaseTime=" + purchaseTime
                + " originalAmount=" + totalAmount
                + " gatewayUrl=" + gatewayUrl
                + " locale=" + locale);
        System.out.println("[PaymentService][DEBUG] Potpisan string (pre potpisa): "
                + merchantId + ";" + terminalId + ";" + purchaseTime + ";" + orderId + "," + delay + ";" + currencyId + ";" + wireAmount + ";;");
        System.out.println("[PaymentService][DEBUG] Generisan Signature (base64, prvih 30 karaktera): "
                + (signature != null && signature.length() > 30 ? signature.substring(0, 30) + "..." : signature));

        // Ne upisujemo jos u uplatnica/pohadja ovde — placanje jos NIJE
        // potvrdjeno (korisnik tek ide na formu banke). Cuvamo samo
        // studentId + listu kurseva vezanih za ovaj orderId, da bismo
        // znali sta da upisemo kada banka potvrdi uspesno placanje
        // (u paymentNotify -> recordSuccessfulPayment()).
        savePendingOrder(orderId, studentId, courseIds, paketi);

        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html><html><head>")
            .append("<meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\">")
            .append("</head><body>")
            .append("<form action=\"").append(gatewayUrl).append("\" method=\"POST\">")
            .append("<input name=\"Version\" type=\"hidden\" value=\"1\" />")
            .append("<input name=\"MerchantID\" type=\"hidden\" value=\"").append(merchantId).append("\" />")
            .append("<input name=\"TerminalID\" type=\"hidden\" value=\"").append(terminalId).append("\" />")
            .append("<input name=\"TotalAmount\" type=\"hidden\" value=\"").append(wireAmount).append("\" />")
            .append("<input name=\"Currency\" type=\"hidden\" value=\"").append(currencyId).append("\" />")
            .append("<input name=\"locale\" type=\"hidden\" value=\"").append(locale).append("\" />")
            .append("<input name=\"PurchaseTime\" type=\"hidden\" value=\"").append(purchaseTime).append("\" />")
            .append("<input name=\"OrderID\" type=\"hidden\" value=\"").append(orderId).append("\" />")
            .append("<input name=\"Delay\" type=\"hidden\" value=\"").append(delay).append("\" />")
            .append("<input name=\"Signature\" type=\"hidden\" value=\"").append(signature).append("\" />")
            .append("<input type=\"submit\" style=\"display:none\" />")
            .append("</form></body></html>");

        return html.toString();
    }

    /**
     * Converts a decimal major-unit amount (e.g. 451.99 RSD) into the
     * integer minor-unit string the gateway expects (e.g. "45199").
     */
    private String toMinorUnits(BigDecimal amount) {
        BigDecimal minorUnits = amount
                .multiply(BigDecimal.valueOf(MINOR_UNIT_FACTOR))
                .setScale(0, RoundingMode.HALF_UP);
        return minorUnits.toPlainString();
    }

    /**
     * Stores what we'll need once the bank confirms payment: WHO paid
     * (studentId) and WHAT they paid for (courseIds), keyed by orderId.
     * We can't write to uplatnica/pohadja yet — the customer hasn't
     * actually paid at this point, they're only about to be sent to the
     * bank's form.
     *
     * REQUIRES this table (create it once, adjust types if your IDs
     * aren't BIGINT):
     *
     *   CREATE TABLE pending_orders (
     *     order_id   VARCHAR(64) PRIMARY KEY,
     *     student_id BIGINT NOT NULL,
     *     course_ids VARCHAR(255) NOT NULL,   -- e.g. "3,7,12"
     *     created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
     *     processed  TINYINT(1) NOT NULL DEFAULT 0
     *   );
     */
    private void savePendingOrder(String orderId, Long studentId, List<Long> courseIds, Map<Long, Long> paketi) {
        String courseIdsCsv = courseIds.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        // "kursId:paketId,..." samo za kurseve iz korpe koji imaju izabran paket
        String paketiCsv = paketi == null ? "" : paketi.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getValue() != null && courseIds.contains(e.getKey()))
                .map(e -> e.getKey() + ":" + e.getValue())
                .collect(Collectors.joining(","));

        String sql = "INSERT INTO pending_orders (order_id, student_id, course_ids, paket_ids) " +
                "VALUES (:orderId, :studentId, :courseIds, :paketi)";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("orderId", orderId)
                .addValue("studentId", studentId)
                .addValue("courseIds", courseIdsCsv)
                .addValue("paketi", paketiCsv.isEmpty() ? null : paketiCsv);
        jdbcTemplate.update(sql, params);
    }

    private Map<Long, Long> parsePaketi(Object paketiCsv) {
        Map<Long, Long> paketi = new java.util.HashMap<>();
        if (paketiCsv == null) return paketi;
        for (String par : paketiCsv.toString().split(",")) {
            String[] delovi = par.trim().split(":");
            if (delovi.length != 2) continue;
            try {
                paketi.put(Long.parseLong(delovi[0].trim()), Long.parseLong(delovi[1].trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return paketi;
    }

    // Cena i paket za jedan kurs iz narudžbine: cena paketa ako je paket tog kursa, inače cena kursa
    private record CenaKursa(BigDecimal cena, Long paketId) {}

    // popust (Black Friday i sl.) se računa u PopustService, isto kao na sajtu
    private CenaKursa cenaKursa(Long kursId, Long paketId) {
        PopustService.Cena c = popustService.cenaKursa(kursId, paketId);
        return new CenaKursa(c.cena() == null ? null : BigDecimal.valueOf(c.cena()), c.paketId());
    }

    /**
     * Reads studentId + courseIds for a given orderId from pending_orders,
     * without touching the "processed" flag. Returns null if the orderId
     * doesn't exist. Shared by recordSuccessfulPayment, recordFailedPayment
     * and getBuyerInfoByOrderId so they all agree on how to parse the row.
     */
    private Map<String, Object> loadPendingOrder(String orderId) {
        try {
            return jdbcTemplate.queryForMap(
                    "SELECT student_id, course_ids, paket_ids, CAST(processed AS SIGNED) AS processed FROM pending_orders WHERE order_id = :orderId",
                    new MapSqlParameterSource("orderId", orderId)
            );
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isProcessed(Map<String, Object> pending) {
        // Kolona "processed" moze doci kao Boolean (ako je TINYINT(1)/BOOLEAN
        // u bazi) ili kao Number (ako je INT) — zavisi od drajvera/tipa
        // kolone, pa moramo da podrzimo oba, inace puca ClassCastException.
        Object processedObj = pending.get("processed");
        if (processedObj instanceof Boolean) {
            return (Boolean) processedObj;
        } else if (processedObj instanceof Number) {
            return ((Number) processedObj).intValue() == 1;
        }
        return false;
    }

    private List<Long> parseCourseIds(String courseIdsCsv) {
        return Arrays.stream(courseIdsCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(Long::parseLong)
                .collect(Collectors.toList());
    }

    /**
     * Called once we've verified the bank's signature says payment
     * succeeded (from PaymentRoute.paymentNotify). For each course in the
     * order:
     *   1. looks up its price (kurs.cena by kursId)
     *   2. inserts a row into platio (status 'P' = Prihvaceno)
     *   3. inserts a row into pohadja (enrollment)
     *
     * Idempotent: if this orderId was already processed (bank retries the
     * NOTIFY call, or /payment/success fires too), it's a no-op.
     *
     * @return true if THIS call is the one that actually recorded the
     *         payment (i.e. it's safe/correct to send the "success" email
     *         now); false if there was nothing to process or it was
     *         already processed earlier (don't send another email).
     */
    public boolean recordSuccessfulPayment(String orderId) {
        Map<String, Object> pending = loadPendingOrder(orderId);
        if (pending == null) {
            System.err.println("[PaymentService] Nema pending_orders zapisa za orderId=" + orderId + " — preskačem upis.");
            return false;
        }

        if (isProcessed(pending)) {
            System.out.println("[PaymentService] orderId=" + orderId + " je već obrađen, preskačem duplikat.");
            return false;
        }

        Long studentId = ((Number) pending.get("student_id")).longValue();
        List<Long> courseIds = parseCourseIds((String) pending.get("course_ids"));
        Map<Long, Long> paketi = parsePaketi(pending.get("paket_ids"));

        LocalDate today = LocalDate.now();

        for (Long kursId : courseIds) {
            CenaKursa cenaKursa = cenaKursa(kursId, paketi.get(kursId));
            BigDecimal cena = cenaKursa.cena();

            // Tabela se zove "platio" (ne "uplatnica" — ta tabela ne postoji
            // u bazi). Kolona "tip" prihvata ili 'UPLATNICA' (rucni/admin
            // unos) ili 'KARTICA' (placeno preko Raiffeisen gateway-a, kao
            // ovde). "status" je char(1) sa CHECK constraint-om koji
            // dozvoljava SAMO 'P' (Prihvaceno), 'O' (Odbijeno) ili 'C' (na
            // Cekanju). Ovde smo vec prosli TranCode proveru u PaymentRoute
            // (transactionApproved) pre nego sto se uopste pozove ova
            // metoda, pa je uplata SIGURNO prihvacena — status mora da
            // bude 'P'.
            jdbcTemplate.update(
                    "INSERT INTO platio (kursId, studentId, datumPlacanja, cenaPlacanja, tip, status, url, paketId) " +
                            "VALUES (:kursId, :studentId, :datum, :cena, 'KARTICA', 'P', NULL, :paketId)",
                    new MapSqlParameterSource()
                            .addValue("kursId", kursId)
                            .addValue("studentId", studentId)
                            .addValue("datum", today)
                            .addValue("cena", cena)
                            .addValue("paketId", cenaKursa.paketId())
            );

            jdbcTemplate.update(
                    "INSERT INTO pohadja (studentId, kursId, daLiJeZavrsioKurs, vremePocetka, paketId) " +
                            "VALUES (:studentId, :kursId, NULL, NULL, :paketId)",
                    new MapSqlParameterSource()
                            .addValue("studentId", studentId)
                            .addValue("kursId", kursId)
                            .addValue("paketId", cenaKursa.paketId())
            );
        }

        jdbcTemplate.update(
                "UPDATE pending_orders SET processed = 1 WHERE order_id = :orderId",
                new MapSqlParameterSource("orderId", orderId)
        );

        return true;
    }

    /**
     * Called once we've verified the bank's signature says payment was
     * DECLINED (from PaymentRoute.paymentNotify, transactionApproved =
     * false but signature still valid). Unlike recordSuccessfulPayment,
     * this does NOT enroll the student (no pohadja insert) — it only
     * leaves a record in platio (status 'O' = Odbijeno) so there's an
     * audit trail of the failed attempt.
     *
     * Same idempotency contract as recordSuccessfulPayment: returns true
     * only if THIS call is the one that recorded it (safe to send the
     * "failure" email now).
     */
    public boolean recordFailedPayment(String orderId) {
        Map<String, Object> pending = loadPendingOrder(orderId);
        if (pending == null) {
            System.err.println("[PaymentService] Nema pending_orders zapisa za orderId=" + orderId + " — preskačem upis odbijene uplate.");
            return false;
        }

        // processed: 0 = nije obradjeno, 1 = uspesno placeno, 2 = odbijeno.
        // Odbijanje ne sme da blokira kasniji uspeh: kupac na stranici banke
        // moze da pokusa ponovo pod ISTIM OrderID-jem i banka posalje 404 pa 000.
        if (isProcessed(pending) || ((Number) pending.get("processed")).intValue() == 2) {
            System.out.println("[PaymentService] orderId=" + orderId + " je već obrađen, preskačem duplikat (odbijena uplata).");
            return false;
        }

        Long studentId = ((Number) pending.get("student_id")).longValue();
        List<Long> courseIds = parseCourseIds((String) pending.get("course_ids"));
        Map<Long, Long> paketi = parsePaketi(pending.get("paket_ids"));

        LocalDate today = LocalDate.now();

        for (Long kursId : courseIds) {
            BigDecimal cena;
            Long paketId = null;
            try {
                CenaKursa cenaKursa = cenaKursa(kursId, paketi.get(kursId));
                cena = cenaKursa.cena();
                paketId = cenaKursa.paketId();
            } catch (Exception e) {
                cena = null;
            }

            jdbcTemplate.update(
                    "INSERT INTO platio (kursId, studentId, datumPlacanja, cenaPlacanja, tip, status, url, paketId) " +
                            "VALUES (:kursId, :studentId, :datum, :cena, 'KARTICA', 'O', NULL, :paketId)",
                    new MapSqlParameterSource()
                            .addValue("kursId", kursId)
                            .addValue("studentId", studentId)
                            .addValue("datum", today)
                            .addValue("cena", cena)
                            .addValue("paketId", paketId)
            );
        }

        jdbcTemplate.update(
                "UPDATE pending_orders SET processed = 2 WHERE order_id = :orderId",
                new MapSqlParameterSource("orderId", orderId)
        );

        return true;
    }

    public record BuyerInfo(String email, String ime, String prezime) {}

    /**
     * Nalazi email i ime/prezime kupca za dati orderId, preko:
     * pending_orders.student_id -> student.studentId -> user.userId (email).
     *
     * Namerno NE proverava "processed" — treba da radi i posle obrade
     * (npr. kad se šalje success/failure mail, pending_orders je već
     * markiran processed=1 u tom trenutku).
     *
     * NAPOMENA: ako se ispostavi da tabela sa emailovima nije "user" nego
     * npr. "users", promeni samo naziv tabele u upitu ispod.
     */
    public BuyerInfo getBuyerInfoByOrderId(String orderId) {
        try {
            Long studentId = jdbcTemplate.queryForObject(
                    "SELECT student_id FROM pending_orders WHERE order_id = :orderId",
                    new MapSqlParameterSource("orderId", orderId),
                    Long.class
            );
            if (studentId == null) {
                return null;
            }

            List<BuyerInfo> results = jdbcTemplate.query(
                    "SELECT u.email AS email, s.ime AS ime, s.prezime AS prezime " +
                            "FROM student s " +
                            "JOIN user u ON u.userId = s.studentId " +
                            "WHERE s.studentId = :studentId",
                    new MapSqlParameterSource("studentId", studentId),
                    (rs, rowNum) -> new BuyerInfo(
                            rs.getString("email"),
                            rs.getString("ime"),
                            rs.getString("prezime")
                    )
            );
            return results.isEmpty() ? null : results.get(0);
        } catch (Exception e) {
            System.err.println("[PaymentService] Greška pri traženju kupca za OrderID=" + orderId + ": " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    /**
     * Builds and signs the outbound authorization-request MAC.
     *
     * Per the official docs ("Data Signature - API"):
     *   MerchantId;TerminalId;PurchaseTime;OrderId,Delay;CurrencyId,AltCurrencyId;Amount,AltAmount;SessionData(SD);
     * Delay is sent in the form (value "0"), so it's comma-joined with
     * OrderID here: "OrderID,Delay". We don't send AltCurrency/AltAmount,
     * so Currency and Amount stay plain. SD is unused (empty field before
     * the final semicolon). Algorithm is SHA256withRSA per the bank's
     * explicit instruction.
     */
    public String generateSignature(
            String purchaseTime,
            String orderId,
            String delay,
            String currencyIdParam,
            String totalAmountMinorUnits
    ) throws Exception {

        String sd = "";    // unused optional session-data field

        String data = merchantId + ";" +
                terminalId + ";" +
                purchaseTime + ";" +
                orderId + "," + delay + ";" +
                currencyIdParam + ";" +
                totalAmountMinorUnits + ";" +
                sd + ";";

        PrivateKey privateKey = loadPrivateKey();

        // Banka (Raiffeisen Srbija) je eksplicitno potvrdila mejlom da je
        // algoritam SHA256withRSA (ne SHA1 iz opste UPC dokumentacije za
        // Ukrajinu — njihova implementacija je ocigledno customizovana).
        Signature signature = Signature.getInstance(signatureAlgorithm);
        signature.initSign(privateKey);
        signature.update(data.getBytes(StandardCharsets.UTF_8));

        return Base64.getEncoder().encodeToString(signature.sign());
    }

    // Verifikacija potpisa prema ZVANICNOJ UPC eCommerceConnect dokumentaciji.
    // KLJUCNO: format NIJE isti za sve rute!
    //
    // Za SUCCESS_URL / NOTIFY_URL:
    //   MerchantId;TerminalId;PurchaseTime;OrderId,Delay;Xid;CurrencyId,AltCurrencyId;Amount,AltAmount;SessionData;TranCode;ApprovalCode;
    // Za FAILURE_URL (kraci, drugaciji format - BEZ SessionData i ApprovalCode):
    //   MerchantId;TerminalId;PurchaseTime;OrderId;Delay;Xid;CurrencyId;Amount;TranCode;
    //
    // Mi ne saljemo AltCurrency/AltAmount pa ta polja uvek izostaju (bez zareza).
    public boolean verifySignature(Map<String, String> params) {
        return verifySignatureInternal(params, false);
    }

    // Koristiti ISKLJUCIVO za /payment/failure — format je drugaciji od success/notify.
    public boolean verifySignatureFailure(Map<String, String> params) {
        return verifySignatureInternal(params, true);
    }

    private boolean verifySignatureInternal(Map<String, String> params, boolean isFailureFormat) {
        try {
            String merchantIdVal = getParamCI(params, "MerchantID");
            String terminalIdVal = getParamCI(params, "TerminalID");
            String purchaseTime = getParamCI(params, "PurchaseTime");
            String orderId = getParamCI(params, "OrderID");
            String xid = getParamCI(params, "XID");
            String currency = getParamCI(params, "Currency");
            String totalAmount = getParamCI(params, "TotalAmount");
            String sd = getParamCI(params, "SD");
            String tranCode = getParamCI(params, "TranCode");
            String approvalCode = getParamCI(params, "ApprovalCode");
            String delay = getParamCI(params, "Delay");
            if (delay.isBlank()) {
                // Delay ume da izostane iz odgovora na /success i /failure
                // (za razliku od /notify gde stize kao "0"), ali banka svejedno
                // racuna potpis kao da je Delay="0" (jer mi UVEK saljemo
                // Delay=0 u originalnom zahtevu - ne koristimo preautorizaciju).
                // Zato moramo da defaultujemo na "0", ne na prazan string.
                delay = "0";
            }
            String signatureBase64 = getParamCI(params, "Signature");

            if (signatureBase64.isBlank()) {
                System.out.println("[PaymentService][DEBUG] verifySignature: nema Signature parametra uopste. Primljeni parametri: " + params);
                return false;
            }

            String data;
            if (isFailureFormat) {
                data = merchantIdVal + ";" +
                        terminalIdVal + ";" +
                        purchaseTime + ";" +
                        orderId + ";" +
                        delay + ";" +
                        xid + ";" +
                        currency + ";" +
                        totalAmount + ";" +
                        tranCode + ";";
            } else {
                String orderPart = delay.isBlank() ? orderId : (orderId + "," + delay);
                data = merchantIdVal + ";" +
                        terminalIdVal + ";" +
                        purchaseTime + ";" +
                        orderPart + ";" +
                        xid + ";" +
                        currency + ";" +
                        totalAmount + ";" +
                        sd + ";" +
                        tranCode + ";" +
                        approvalCode + ";";
            }

            System.out.println("[PaymentService][DEBUG] verifySignature (" + (isFailureFormat ? "FAILURE format" : "SUCCESS/NOTIFY format") + ") - string koji proveravamo: " + data);
            System.out.println("[PaymentService][DEBUG] verifySignature - Signature koji je banka poslala (prvih 30 karaktera): "
                    + (signatureBase64.length() > 30 ? signatureBase64.substring(0, 30) + "..." : signatureBase64));

            byte[] signatureBytes = Base64.getDecoder().decode(signatureBase64);
            PublicKey publicKey = loadBankPublicKey();

            boolean valid = verifyWithAlgorithm(data, signatureBytes, publicKey, signatureAlgorithm);
            System.out.println("[PaymentService][DEBUG] verifySignature rezultat: " + valid);
            return valid;

        } catch (Exception e) {
            System.err.println("[PaymentService][DEBUG] verifySignature izuzetak: " + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }

    // Isti case-insensitive lookup kao u PaymentRoute.getParamCaseInsensitive —
    // banka ume da posalje nazive parametara sa razlicitim velikim/malim
    // slovima, pa ovde MORA da se koristi isti pristup, inace se potpis
    // nikad ne poklapa (polja ispadnu prazna) i validna uplata se
    // pogresno tretira kao neuspesna.
    private String getParamCI(Map<String, String> params, String key) {
        if (params == null) return "";
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue() == null ? "" : entry.getValue();
            }
        }
        return "";
    }

    private boolean verifyWithAlgorithm(String data, byte[] signatureBytes, PublicKey publicKey, String algorithm) throws Exception {
        Signature signature = Signature.getInstance(algorithm);
        signature.initVerify(publicKey);
        signature.update(data.getBytes(StandardCharsets.UTF_8));
        return signature.verify(signatureBytes);
    }

    private PrivateKey loadPrivateKey() throws Exception {
        byte[] keyBytes = readResourceBytes(privateKeyPath);
        String keyString = new String(keyBytes, StandardCharsets.UTF_8);

        String cleanedKey = keyString
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("-----BEGIN RSA PRIVATE KEY-----", "")
                .replace("-----END RSA PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");

        byte[] decodedBytes = Base64.getDecoder().decode(cleanedKey);

        PKCS8EncodedKeySpec privSpec = new PKCS8EncodedKeySpec(decodedBytes);
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        return keyFactory.generatePrivate(privSpec);
    }

    private PublicKey loadBankPublicKey() throws Exception {
        byte[] keyBytes = readResourceBytes(bankPublicKeyPath);
        String keyString = new String(keyBytes, StandardCharsets.UTF_8);

        if (keyString.contains("-----BEGIN CERTIFICATE-----")) {
            CertificateFactory fact = CertificateFactory.getInstance("X.509");
            X509Certificate cert = (X509Certificate) fact.generateCertificate(new ByteArrayInputStream(keyBytes));
            return cert.getPublicKey();
        }

        String cleanedKey = keyString
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace("-----BEGIN RSA PUBLIC KEY-----", "")
                .replace("-----END RSA PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");

        byte[] decodedBytes = Base64.getDecoder().decode(cleanedKey);

        X509EncodedKeySpec pubSpec = new X509EncodedKeySpec(decodedBytes);
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        return keyFactory.generatePublic(pubSpec);
    }

    private byte[] readResourceBytes(String path) throws Exception {
        Resource resource = resourceLoader.getResource(
                path.startsWith("classpath:") ? path : "file:" + path
        );
        try (InputStream in = resource.getInputStream()) {
            return in.readAllBytes();
        }
    }
}
