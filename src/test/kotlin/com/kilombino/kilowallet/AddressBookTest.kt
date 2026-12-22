package com.kilombino.kilowallet

import com.kilombino.kilowallet.AddressBook.Branch
import com.kilombino.kilowallet.AddressBook.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The ADDRESSES tab (as Kilowallet 1.7.5): derivation order, used / with balance / skipped, and the unused tail. */
class AddressBookTest {
    @Test fun derivationOrderUsedBalanceAndTheTail() {
        val rec = Branch(used = setOf(0, 2), balance = mapOf(2 to 5_000L), top = 3)
        val chg = Branch(used = setOf(0, 1), balance = mapOf(1 to 700L), top = 2)
        val s = AddressBook.slots(listOf(Triple(false, rec, chg)), newTaproot = false, gap = 20)
        val head = s.filter { it.kind != Kind.FRESH }.map { Triple(it.branch, it.index, it.kind) }
        assertEquals(listOf(Triple(0, 0, Kind.USED), Triple(0, 1, Kind.SKIPPED), Triple(0, 2, Kind.FUNDED),
            Triple(1, 0, Kind.USED), Triple(1, 1, Kind.FUNDED)), head)
        assertEquals(5_000L, s[2].balance)
        val tail = s.filter { it.kind == Kind.FRESH }
        assertEquals((3 until 23).toList(), tail.map { it.index })
        assertTrue(tail.all { it.branch == 0 && !it.taproot })
        val j = AddressBook.json(s, { "a${it.branch}/${it.index}" }, { "m/84'/0'/0'/${it.branch}/${it.index}" })
        assertEquals(4, j.getInt("used")); assertEquals(2, j.getInt("funded")); assertEquals(20, j.getInt("fresh"))
        assertEquals("funded", j.getJSONArray("addresses").getJSONObject(2).getString("kind"))
    }

    /** More than 20 listed: 5 at the end; never more than the gap; the next one handed out is where the tail starts. */
    @Test fun tailRuleAndStart() {
        assertEquals(20, AddressBook.unusedTail(20, 20)); assertEquals(5, AddressBook.unusedTail(21, 20)); assertEquals(10, AddressBook.unusedTail(0, 10))
        val many = Branch((0 until 30).toSet(), emptyMap(), 30)
        val s = AddressBook.slots(listOf(Triple(false, many, Branch(emptySet(), emptyMap(), 0))), false, 20)
        assertEquals((30 until 35).toList(), s.filter { it.kind == Kind.FRESH }.map { it.index })
        // The page showed index 4 already (top 5): the tail starts after it, 0–4 listed.
        val shown = AddressBook.slots(listOf(Triple(false, Branch(setOf(0), emptyMap(), 5), Branch(emptySet(), emptyMap(), 0))), false, 20)
        assertEquals(listOf(Kind.USED, Kind.SKIPPED, Kind.SKIPPED, Kind.SKIPPED, Kind.SKIPPED), shown.filter { it.kind != Kind.FRESH }.map { it.kind })
        assertEquals(5, shown.first { it.kind == Kind.FRESH }.index)
    }

    /** The Taproot account after the wallet's own; the tail from the account new addresses come from. */
    @Test fun taprootAccount() {
        val own = Triple(false, Branch(setOf(0), mapOf(0 to 1L), 1), Branch(emptySet(), emptyMap(), 0))
        val tr = Triple(true, Branch(setOf(0), mapOf(0 to 9L), 1), Branch(emptySet(), emptyMap(), 0))
        val s = AddressBook.slots(listOf(tr, own), newTaproot = true, gap = 20)
        assertEquals(listOf(false, true), s.filter { it.kind != Kind.FRESH }.map { it.taproot })
        assertTrue(s.filter { it.kind == Kind.FRESH }.all { it.taproot })
        assertEquals(1, s.first { it.kind == Kind.FRESH }.index)
    }

    /** Change indexes reserved by coinjoin seats or sends that never went out are not "used": only those a transaction paid to. */
    @Test fun reservedChangeIsNotUsed() {
        // The reported case: 65 change indexes reserved by rounds, only #0 ever paid (and still funded).
        val chg = Branch(used = setOf(0), balance = mapOf(0 to 1_000L), top = 66)
        val s = AddressBook.slots(listOf(Triple(false, Branch(emptySet(), emptyMap(), 0), chg)), false, 20)
        val change = s.filter { it.branch == 1 }
        // As the app: the change branch goes up to its last used index only.
        assertEquals(listOf(Triple(1, 0, Kind.FUNDED)), change.map { Triple(it.branch, it.index, it.kind) })
        val j = AddressBook.json(s, { "a" }, { "p" })
        assertEquals(1, j.getInt("used")); assertEquals(1, j.getInt("funded"))
        // A reserved index below a used one shows as skipped (not used), as a gap does in the app.
        val gap = AddressBook.slots(listOf(Triple(false, Branch(emptySet(), emptyMap(), 0), Branch(setOf(0, 3), emptyMap(), 10))), false, 20)
            .filter { it.branch == 1 }.map { it.kind }
        assertEquals(listOf(Kind.USED, Kind.SKIPPED, Kind.SKIPPED, Kind.USED), gap)
    }

    @Test fun emptyWallet() {
        val s = AddressBook.slots(listOf(Triple(false, Branch(emptySet(), emptyMap(), 0), Branch(emptySet(), emptyMap(), 0))), false, 20)
        assertEquals((0 until 20).toList(), s.map { it.index })
    }
}
