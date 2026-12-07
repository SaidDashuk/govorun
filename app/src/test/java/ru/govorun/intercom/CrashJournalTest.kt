package ru.govorun.intercom

import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashJournalTest {
    @get:Rule val root=TemporaryFolder()

    @Test fun fatalSurvivesRestartWithoutMessageOrThreadName() {
        val dir=root.newFolder()
        val log=CrashJournal(dir)
        log.event("select.group")
        val problem=IllegalStateException("govorun://join/private",UnsatisfiedLinkError("secret token"))
        var delivered=false
        log.handler { _,e -> delivered=e===problem }.uncaughtException(Thread("private-name"),problem)
        val reopened=CrashJournal(dir)
        val report=reopened.read()
        check(delivered && reopened.hasCrash())
        check(report.contains("select.group") && report.contains("IllegalStateException") &&
            report.contains("UnsatisfiedLinkError") && report.contains("CrashJournalTest"))
        check(!report.contains("private") && !report.contains("secret"))
        reopened.acknowledge()
        check(!reopened.hasCrash() && reopened.read()==report)
    }

    @Test fun rotateKeepLatestAndClear() {
        val log=CrashJournal(root.newFolder(),1024)
        repeat(220) { log.event("stage.$it") }
        val report=log.read()
        check("stage.219" in report && "stage.0\n" !in report && report.toByteArray().size<=2048)
        log.clear()
        check(log.read().isEmpty())
    }

    @Test fun brokenStorageCannotMaskOriginalCrash() {
        val journal=CrashJournal(root.newFile())
        var calls=0
        journal.event("start")
        journal.handler { _,_ -> calls++ }.uncaughtException(Thread.currentThread(),RuntimeException("private"))
        check(calls==1)
    }
}
