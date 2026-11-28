package com.liam.rafale

/** Remplacé par le module Vector quand il est actif dans Rafale (mode root). */
object ModuleStatus {
    @JvmStatic
    fun isActive(): Boolean = System.nanoTime() < 0   // jamais vrai sans le module ; non constant pour ne pas être inliné
}
