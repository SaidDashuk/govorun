package ru.govorun.core

import kotlin.test.*

class ProjectTest {
    @Test fun eventIncludesExactlyTwoRolesAndGroups(){
        val r=Room.create("id","Концерт","abc","Саша","event")
        assertEquals(listOf("Режиссерская","Операторская"),r.groups.values.toList())
        assertEquals(listOf("Режиссер","Оператор-постановщик"),r.roles)
        assertEquals("Режиссер",r.member("abc")?.role)
        assertTrue(r.isAdmin("abc"))
    }
    @Test fun customHasNoImplicitGroupsOrRoles(){
        val r=Room.create("id","Команда","abc","Саша","empty")
        assertTrue(r.groups.isEmpty()&&r.roles.isEmpty())
        assertTrue(r.member("abc")!!.role.isEmpty())
        assertTrue(r.member("abc")!!.memberships.isEmpty())
        assertTrue(r.isAdmin("abc"))
        assertTrue(r.add("abc","def","Тамара","",emptySet()))
        assertTrue(r.roles.isEmpty())
        assertTrue(r.can("abc","u:def"))
        assertTrue(r.change("abc","group","gNew","Сцена"))
        assertTrue(r.change("abc","role","def","Ведущий"))
        assertEquals(listOf("Ведущий"),r.roles)
        assertTrue(r.change("abc","groups","def","gNew"))
        assertTrue(r.belongs("def","gNew"))
    }
}
