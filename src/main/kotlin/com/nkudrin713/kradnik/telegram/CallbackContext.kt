package com.nkudrin713.kradnik.telegram

data class CallbackContext(val id: String, val userId: Long, val updateId: Int, val address: MessageAddress?)
