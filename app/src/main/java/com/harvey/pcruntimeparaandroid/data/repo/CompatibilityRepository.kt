package com.harvey.pcruntimeparaandroid.data.repo

import com.harvey.pcruntimeparaandroid.data.db.CompatibilityDao
import com.harvey.pcruntimeparaandroid.data.db.CompatibilityReportEntity
import kotlinx.coroutines.flow.Flow

/**
 * Repositorio de la base de compatibilidad (Fase 11): consulta y edición de
 * informes de juegos (versión, FPS, problemas y soluciones).
 */
class CompatibilityRepository(
    private val compatibilityDao: CompatibilityDao,
) {

    fun observeAll(): Flow<List<CompatibilityReportEntity>> = compatibilityDao.observeAll()

    fun observeCount(): Flow<Int> = compatibilityDao.observeCount()

    suspend fun getReport(id: Long): CompatibilityReportEntity? = compatibilityDao.getById(id)

    suspend fun upsert(report: CompatibilityReportEntity): Long = compatibilityDao.upsert(report)

    suspend fun delete(id: Long) = compatibilityDao.deleteById(id)
}