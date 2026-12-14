package app.continuum.share

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertTrue

class CardOrderTest {
    private val ids = listOf("target", "shared", "compose", "options", "jobs")

    @Test fun default_when_nothing_stored() {
        assertEquals(ids, sanitizeCardOrder(null, ids))
        assertEquals(ids, sanitizeCardOrder(emptyList(), ids))
    }

    @Test fun stored_order_is_respected() {
        val stored = listOf("jobs", "target", "options", "compose", "shared")
        assertEquals(stored, sanitizeCardOrder(stored, ids))
    }

    @Test fun unknown_ids_are_dropped() {
        val stored = listOf("jobs", "ghost", "target", "options", "compose", "shared")
        assertEquals(listOf("jobs", "target", "options", "compose", "shared"), sanitizeCardOrder(stored, ids))
    }

    @Test fun duplicates_collapse_and_missing_are_appended() {
        val stored = listOf("jobs", "jobs", "target")
        assertEquals(listOf("jobs", "target", "shared", "compose", "options"), sanitizeCardOrder(stored, ids))
    }

    @Test fun every_card_appears_exactly_once() {
        for (stored in listOf(listOf("jobs"), listOf("jobs", "jobs"), listOf("ghost"), emptyList())) {
            val out = sanitizeCardOrder(stored, ids)
            assertEquals(ids.size, out.size)
            assertEquals(ids.toSet(), out.toSet())
        }
    }

    @Test fun encode_parse_round_trip() {
        val order = listOf("options", "target", "jobs", "shared", "compose")
        assertEquals(order, parseCardOrder(encodeCardOrder(order)))
        assertEquals(null, parseCardOrder(null))
        assertEquals(null, parseCardOrder(""))
        assertEquals(null, parseCardOrder(" , , "))
    }
}

class DropIndexTest {
    private val order = listOf("a", "b", "c", "d")
    private val uneven = mapOf("a" to 100, "b" to 400, "c" to 80, "d" to 250)

    @Test fun small_drag_stays_put() {
        assertEquals(0, resolveDropIndex(order, uneven, "a", 20f))
        assertEquals(0, resolveDropIndex(order, uneven, "a", 0f))
    }

    @Test fun crosses_a_tall_neighbour_only_past_its_half() {
        // الجار b ارتفاعه 400: نص الطريق 200
        assertEquals(0, resolveDropIndex(order, uneven, "a", 190f))
        assertEquals(1, resolveDropIndex(order, uneven, "a", 210f))
        // وبعد كده لازم يقطع ارتفاع b كامل + نص c (80/2) قبل ما ينزل لـc
        assertEquals(1, resolveDropIndex(order, uneven, "a", 420f))
        assertEquals(2, resolveDropIndex(order, uneven, "a", 500f))
    }

    @Test fun upward_uses_the_neighbour_above() {
        // الجار فوق d هو c ارتفاعه 80: نص الطريق 40
        assertEquals(3, resolveDropIndex(order, uneven, "d", -30f))
        assertEquals(2, resolveDropIndex(order, uneven, "d", -60f))
        // بعد c لازم يقطع نص b (400/2=200) قبل ما ينزل مكانه
        assertEquals(2, resolveDropIndex(order, uneven, "d", -260f))
        assertEquals(1, resolveDropIndex(order, uneven, "d", -300f))
        // وكمان نص a (100/2=50) للوصول للأول
        assertEquals(0, resolveDropIndex(order, uneven, "d", -700f))
    }

    @Test fun cancels_and_bounds_are_safe() {
        assertEquals(0, resolveDropIndex(order, uneven, "a", -400f))   // فوق الأول
        assertEquals(3, resolveDropIndex(order, uneven, "d", 900f))    // تحت الآخر
        assertEquals(-1, resolveDropIndex(order, uneven, "ghost", 300f))
        assertEquals(0, resolveDropIndex(order, uneven, "a", 20f))     // إلغاء = مفيش حركة
    }

    @Test fun unknown_heights_block_the_move() {
        assertEquals(0, resolveDropIndex(order, mapOf("a" to 100), "a", 300f))
    }
}

class PortCheckTest {
    @Test fun empty_and_junk_are_rejected() {
        assertEquals(PortCheck.Empty, validatePort("", 53317))
        assertEquals(PortCheck.Empty, validatePort("   ", 53317))
        assertEquals(PortCheck.NotANumber, validatePort("53a17", 53317))
        assertEquals(PortCheck.NotANumber, validatePort("-1", 53317))
    }

    @Test fun range_is_enforced() {
        assertEquals(PortCheck.OutOfRange, validatePort("80", 53317))
        assertEquals(PortCheck.OutOfRange, validatePort("1023", 53317))
        assertEquals(PortCheck.OutOfRange, validatePort("65536", 53317))
        assertEquals(PortCheck.OutOfRange, validatePort("99999999999", 53317))
    }

    @Test fun same_port_is_not_a_change() {
        assertEquals(PortCheck.Unchanged, validatePort("53317", 53317))
    }

    @Test fun valid_port_passes_with_value() {
        val r = validatePort("53318", 53317)
        assertTrue(r is PortCheck.Ok)
        assertEquals(53318, (r as PortCheck.Ok).port)
        assertTrue(validatePort("1024", 53317) is PortCheck.Ok)
        assertTrue(validatePort("65535", 53317) is PortCheck.Ok)
    }
}

class PortControllerTest {
    private class Fake(
        val busyPorts: MutableSet<Int?> = mutableSetOf(),
        var saved: Int? = 53317
    ) {
        val booted = mutableListOf<Int?>()
        val saves = mutableListOf<Int?>()
        val controller = PortController(
            currentPort = 53317,
            save = { p -> saved = p; saves += p },
            boot = { port ->
                booted += port
                if (port in busyPorts) Result.failure(IllegalStateException("address in use"))
                else Result.success(Unit)
            }
        )
    }

    @Test fun busy_new_port_restores_previous_listener_and_saved_port() {
        val f = Fake(busyPorts = mutableSetOf<Int?>(53318))
        val r = f.controller.apply(53318, activeTransfers = false)
        assertTrue(r is PortApply.Reverted)
        assertEquals(53317, (r as PortApply.Reverted).previous)
        // جرّب الجديد، وبعدين رجّع القديم — بالترتيب ده بالظبط
        assertEquals(listOf<Int?>(53318, 53317), f.booted)
        assertEquals(53317, f.saved)
        assertTrue(f.saves.last() == 53317)
    }

    @Test fun free_port_is_applied_and_saved() {
        val f = Fake()
        val r = f.controller.apply(53320, activeTransfers = false)
        assertTrue(r is PortApply.Applied)
        assertEquals(listOf<Int?>(53320), f.booted)
        assertEquals(53320, f.saved)
    }

    @Test fun active_transfer_blocks_any_change() {
        val f = Fake()
        val r = f.controller.apply(53320, activeTransfers = true)
        assertTrue(r is PortApply.Blocked)
        assertTrue(f.booted.isEmpty())
        assertEquals(53317, f.saved)
    }

    @Test fun failure_on_both_ports_reports_node_stopped_and_keeps_previous_saved() {
        val f = Fake(busyPorts = mutableSetOf<Int?>(53318, 53317))
        val r = f.controller.apply(53318, activeTransfers = false)
        // الاتنين فشلوا: مفيش نود شغال، فالحالة لازم تكون Failed مش Reverted
        assertTrue(r is PortApply.Failed)
        assertEquals(listOf<Int?>(53318, 53317), f.booted)
        assertEquals(53317, f.saved)
    }
}
