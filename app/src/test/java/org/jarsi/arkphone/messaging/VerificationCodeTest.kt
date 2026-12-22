package org.jarsi.arkphone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VerificationCodeTest {
    @Test
    fun supportedLanguagesFormatsAndLeadingZeros() {
        mapOf(
            "G-123456 is your verification code" to "123456",
            "Koodisi on 123 456" to "123456",
            "Din verifieringskod är 0042." to "0042",
            "Ihr BESTÄTIGUNGSCODE: 135790" to "135790",
            "Votre code est 5678" to "5678",
            "Tu código es 12345678" to "12345678",
            "Sinu kinnituskood on 4321" to "4321",
            "Ваш КОД: 123-456" to "123456",
            "Seu codigo: 654321" to "654321",
            "Il tuo codice è 9876" to "9876",
            "Twój kod to 0000" to "0000",
            "OTP 123-456" to "123456",
            "PIN 0042" to "0042",
            "2fa: G-123 456." to "123456",
            "code" + " ".repeat(40) + "1234" to "1234",
        ).forEach { (text, digits) -> assertEquals(text, digits, verificationCode(text)) }
    }

    @Test
    fun rejectsAmbiguityAccountNumbersDatesPricesAndOrdinaryWords() {
        listOf(
            "123456", "Code 1234 or 5678", "Code 1234 " + "x".repeat(50) + " 5678",
            "code" + " ".repeat(41) + "1234", "postcode 1234", "codeword 1234", "кодекс 1234",
            "Koodi 1234 €", "EUR 1234 code", "code 1,234.56", "code 1234,00", "code $1234",
            "Code 21.12.2026", "code 2026-01-02", "code 12/24/2026", "code 1234:56",
            "OTP +358401234567", "code +358 40 1234567", "code (040) 1234567", "code 040-1234567",
            "code +123456", "code 123456789", "code 123 456 789", "code 1234567 89",
            "OTP 123", "OTP a1234", "MFA 1234b", "tan solo 1234", "pin the year 2026",
            "Code: 20261221", "OTP 31122026", "code 21/12/2026", "code 2026.01.05", "code 1234 USD",
            "code 1234-56", "code +44 (0) 123456", "code: 12:34:56", "code 1234 €",
            "code 1234 plus a second OTP 123-456", "CODE 1234.50", "code tel: 1234567",
        ).forEach { assertNull(it, verificationCode(it)) }
    }

    @Test
    fun inflectedAndCompoundCodeWords() {
        mapOf(
            "Käytä koodia 771204 kirjautumiseen" to "771204",
            "Kertakäyttökoodi 550927" to "550927",
            "Vahvistuskoodin 123456 avulla pääset sisään" to "123456",
            "Varmennuskoodisi on 482913" to "482913",
            "Koodilla 123456 pääset sisään" to "123456",
            "Noutokoodi 4471" to "4471",
            "Koden är 660318" to "660318",
            "Använd koden 123456" to "123456",
            "Aktiveringskod 4821" to "4821",
            "Ihr Verifizierungscode lautet 123456" to "123456",
            "Aktivierungscode: 4821" to "4821",
            "Sinu kinnituskoodi on 1234" to "1234",
            "Użyj kodu 123456" to "123456",
            "Воспользуйтесь кодом 1234" to "1234",
            "KIRJAUTUMISKOODILLASI 0023" to "0023",
            "Använd engångskoden 0023" to "0023",
            "Mit dem Zugangscode 1234" to "1234",
            "Ihr Registrierungscode lautet 1234" to "1234",
            "Ihr Verifikationscode lautet 123456" to "123456",
            "Transaktionscode: 4821" to "4821",
            "Ihr Freischaltcode lautet 4821" to "4821",
            "Dein Gerätecode: 1234" to "1234",
            "Selle turvakoodiga 1234" to "1234",
            "Z kodem 1234" to "1234",
            "Для подтверждения кода 1234" to "1234",
            "123456" + " ".repeat(40) + "vahvistuskoodin" to "123456",
        ).forEach { (text, digits) -> assertEquals(text, digits, verificationCode(text)) }
    }

    @Test
    fun repeatedDigitsAreOneCodeEvenWithGroupingAndAnOriginLine() {
        listOf(
            "Your code is 123456.\n\n@example.com #123456",
            "Koodisi on 123 456.\n\n@example.com #123456",
            "G-123456 is your code. Again: 123-456",
            "123456 " + "x".repeat(50) + " koodia 123456",
            "Koden 123456 123456",
            "Your code is 123456.\n123456",
        ).forEach { assertEquals(it, "123456", verificationCode(it)) }
        assertEquals("001234", verificationCode("OTP 001-234\n@example.com #001234"))
    }

    @Test
    fun extraLettersOtherNumbersAndUnrelatedWordsStillFail() {
        listOf(
            "Kodin Terra 2024 kuvasto", "Koodari 1234", "kodeks 1234", "кодекс 1234",
            "codeword 1234", "Code 1234 or 5678", "Your code is 123456. Ref #654321",
            "Koodiautomaatti 1234", "postcodes 1234", "barcode 1234", "decode 1234",
            "Koodia 123456\n@example.com #123456\nRef #654321", "OTP 001234 or 1234",
            "Koodilla" + " ".repeat(41) + "123456\n@example.com #123456",
            "PIN is 123456\n@example.com #123456", "Koodilla 1234 €", "Koden +46 70 1234567",
            "Code 1234-1234", "Code 1234 - 1234", "Code 1234,1234", "Code (1234) 1234",
            "Käytä koodia 21.12.2026", "Kod 123456 789", "Kod 123456 123456 €",
        ).forEach { assertNull(it, verificationCode(it)) }
    }
}
