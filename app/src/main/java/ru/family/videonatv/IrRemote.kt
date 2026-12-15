package ru.family.videonatv

import android.content.Context
import android.hardware.ConsumerIrManager

object IrRemote {
    // Samsung TV IR protocol (38 kHz):
    // header 4500/4500 us, bit mark 560 us, '1' space 1690 us, '0' space 560 us, stop 560 us.
    // Power code 0xE0E040BF (customer 0x07, command 0x02), sent MSB first.
    private const val SAMSUNG_POWER = 0xE0E040BFL
    private const val SAMSUNG_ENTER = 0xE0E016E9L

    fun hasEmitter(context: Context): Boolean {
        return try {
            val ir = context.applicationContext.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
            ir?.hasIrEmitter() == true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildSamsungPattern(code: Long): IntArray {
        val p = ArrayList<Int>(80)
        p.add(4500) // header mark
        p.add(4500) // header space
        for (i in 31 downTo 0) {
            val bit = (code shr i) and 1L
            p.add(560) // bit mark
            p.add(if (bit == 1L) 1690 else 560) // bit space
        }
        p.add(560) // stop mark
        p.add(30000) // trailing gap (off); also makes pattern length even for Android IR HAL
        return p.toIntArray()
    }

    private fun transmit(context: Context, code: Long) {
        val ir = try {
            context.applicationContext.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        } catch (_: Exception) {
            null
        }
        if (ir == null || !ir.hasIrEmitter()) {
            throw UserException("В этом телефоне нет ИК-передатчика. ИК-пульт недоступен.")
        }
        try {
            ir.transmit(38000, buildSamsungPattern(code))
        } catch (e: Exception) {
            throw UserException("Не удалось отправить ИК-сигнал: ${e.message ?: "ошибка"}")
        }
    }

    fun togglePower(context: Context) = transmit(context, SAMSUNG_POWER)

    fun pressOk(context: Context) = transmit(context, SAMSUNG_ENTER)
}
