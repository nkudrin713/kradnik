package com.nkudrin713.kradnik.telegram

import com.nkudrin713.kradnik.download.delivery.MessageAddress

data class CallbackContext(val id: String, val userId: Long, val updateId: Int, val address: MessageAddress?)
