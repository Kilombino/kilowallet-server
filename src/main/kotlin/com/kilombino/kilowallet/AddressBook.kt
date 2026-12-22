package com.kilombino.kilowallet

import org.json.JSONArray
import org.json.JSONObject

/**
 * The ADDRESSES tab (Kilowallet 1.7.5, WalletTabsLogic.addressSlots): every address of the wallet in
 * derivation order — account by account (the wallet's own, then Taproot), receive before change, index by
 * index — saying which are used, which hold a balance and how much, then unused receive addresses to hand out.
 * Here the node's wallet says what was used; this only puts it in order.
 */
object AddressBook {
    enum class Kind { FUNDED, USED, SKIPPED, FRESH }

    /** One account's branch as the node knows it: [used] indexes, [balance] by index, [top] = the next one to hand out. */
    data class Branch(val used: Set<Int>, val balance: Map<Int, Long>, val top: Int)

    /** One address of the list (the account [taproot] or not). */
    data class Slot(val taproot: Boolean, val branch: Int, val index: Int, val kind: Kind, val balance: Long)

    /** At the end of the list: 20 unused receive addresses, or 5 when the list is already long (more than [LONG] above). */
    const val LONG = 20

    /** As the app: 20 while few are listed, 5 past [LONG]; never more than [gap], so the node's wallet sees a payment to any. */
    fun unusedTail(listed: Int, gap: Int): Int = minOf(gap.coerceAtLeast(1), if (listed > LONG) 5 else 20)

    /**
     * [accounts]: (taproot?, receive branch, change branch), the wallet's own first. On the receive branch of the account
     * new addresses come from ([newTaproot]) the list goes up to the next one to hand out, so a skipped one shows; the
     * tail starts there. A change index below the change branch's [Branch.top] was only reserved (a send, a coinjoin seat):
     * it is used when a transaction paid to it ([Branch.used]), as on the receive branch.
     */
    fun slots(accounts: List<Triple<Boolean, Branch, Branch>>, newTaproot: Boolean, gap: Int): List<Slot> {
        val out = ArrayList<Slot>()
        for ((tr, rec, chg) in accounts.sortedBy { if (it.first) 1 else 0 }) for ((b, br) in listOf(0 to rec, 1 to chg)) {
            val lastUsed = (br.used + br.balance.filterValues { it > 0 }.keys).maxOrNull()?.plus(1) ?: 0
            val end = when {
                b == 0 && tr == newTaproot -> maxOf(lastUsed, br.top)
                b == 1 -> maxOf(lastUsed, br.top)
                else -> lastUsed
            }
            for (i in 0 until end) {
                val bal = br.balance[i] ?: 0
                val kind = when {
                    bal > 0 -> Kind.FUNDED
                    i in br.used -> Kind.USED
                    else -> Kind.SKIPPED
                }
                out += Slot(tr, b, i, kind, bal)
            }
        }
        val rec = accounts.firstOrNull { it.first == newTaproot }?.second ?: return out
        val from = maxOf(rec.top, (rec.used + rec.balance.filterValues { it > 0 }.keys).maxOrNull()?.plus(1) ?: 0)
        val tail = unusedTail(out.size, gap)
        for (i in from until from + tail) out += Slot(newTaproot, 0, i, Kind.FRESH, 0)
        return out
    }

    /** The page's list: each slot with its address and path ([address]/[path] derive them). */
    fun json(slots: List<Slot>, address: (Slot) -> String, path: (Slot) -> String): JSONObject =
        JSONObject().put("addresses", JSONArray(slots.map { s ->
            JSONObject().put("address", address(s)).put("path", path(s)).put("branch", s.branch).put("index", s.index)
                .put("taproot", s.taproot).put("kind", s.kind.name.lowercase()).put("balance", s.balance)
        })).put("used", slots.count { it.kind == Kind.FUNDED || it.kind == Kind.USED })
            .put("funded", slots.count { it.kind == Kind.FUNDED }).put("fresh", slots.count { it.kind == Kind.FRESH })
}
