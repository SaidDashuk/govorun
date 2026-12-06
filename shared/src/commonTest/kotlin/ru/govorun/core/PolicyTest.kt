package ru.govorun.core
import kotlin.test.*

class PolicyTest {
    private fun room() = Room.create("set", "Смена", "a", "Иван Иванович")
    @Test fun presetsAndAdmin() {
        val r = room()
        assertEquals(listOf("Операторы","Художники","Постановщики","Грим","Костюм","Администрация","Звук","Светики"), r.groups.values.toList())
        assertEquals(listOf("Режиссер","Второй режиссер","ОперПост","Гафер","Асс.по актерам"), presets())
        assertFalse(r.change("a","admin","a","0"))
        assertFalse(r.change("nobody","group","x","Взлом"))
        assertTrue(r.people.getValue("a").admin)
    }
    @Test fun roleNamesNeverGrantAccess() {
        val r=room()
        assertTrue(r.add("a","b","Елена","Гафер",setOf("g0")))
        assertTrue(r.add("a","c","Пётр","Гафер",setOf("g0")))
        assertTrue(r.can("b","u:c"))
        assertFalse(r.can("c","u:c"))
        assertTrue(r.change("a","deny","b","u:c"))
        assertFalse(r.can("b","u:c"))
        assertTrue(r.can("c","u:b"))
        assertFalse(r.change("c","allow","b","u:c"))
        assertEquals(setOf("c"), r.audience("b","g:g0"))
        assertTrue(r.change("a","admin","c","1"))
        assertTrue(r.change("c","group","wardrobe","Костюмеры"))
    }
    @Test fun foreignGroupsAllowSendingButNotHistory() {
        val r=room()
        r.add("a","b","Елена","Свет",setOf("g1"))
        r.add("a","c","Пётр","Режиссер",setOf("g2"))
        assertFalse(r.can("b","g:g2"))
        r.change("a","allow","b","g:g2")
        assertEquals(setOf("c"),r.audience("b","g:g2"))
        assertFalse(r.history("b","g:g2"))
        assertTrue(r.history("c","g:g2"))
        assertFalse(r.history("a","g:g2"))
        assertTrue(r.change("a","remove","b",""))
        assertFalse(r.can("b","g:g2"))
    }
    @Test fun groupTreeCovers128ExactlyOnce() {
        val p=(1..128).map { "member-$it" }
        val visited=mutableSetOf<String>()
        fun visit(id:String) {
            assertTrue(visited.add(id))
            val children=branches(p,id)
            assertTrue(children.size<=4)
            children.forEach { visit(it) }
        }
        visit(p.first())
        assertEquals(p.toSet(),visited)
    }
    @Test fun directChatsAreSymmetricAndSeparate() {
        assertEquals(thread("aaa","u:bbb"),thread("bbb","u:aaa"))
        assertNotEquals(thread("ccc","u:bbb"),thread("bbb","u:aaa"))
        assertEquals("g:g4",thread("a","g:g4"))
    }
}
