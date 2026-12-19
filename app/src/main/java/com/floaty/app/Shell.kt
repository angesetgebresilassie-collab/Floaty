package com.floaty.app

/** Holds the bound Shizuku user service so the floating windows can use it. */
object Shell {
    @Volatile var service: IUserService? = null
}
