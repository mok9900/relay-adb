package kr.dot.relay.backup

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

internal class AdbQueryInterrupted(val phase:String, cause:IOException):
    IOException("$phase 응답이 3회 연속 중단됐습니다. 선택한 항목은 유지됩니다.",cause)

/**
 * Only for idempotent, fully buffered queries. Never replay a write or append to
 * a partially read file. Check the same approved session before every retry.
 */
internal inline fun <T> readAdbQuery(phase:String, checkSession:()->Unit, query:()->T):T {
    var failures=0
    while(true) {
        checkSession()
        try {
            val answer=query()
            checkSession()
            return answer
        } catch (e:IOException) {
            checkSession()
            if(e !is EOFException && e !is SocketTimeoutException && e !is SocketException) throw e
            if(++failures==3) throw AdbQueryInterrupted(phase,e)
        }
    }
}
