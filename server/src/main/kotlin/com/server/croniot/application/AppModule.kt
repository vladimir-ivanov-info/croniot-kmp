package com.server.croniot.application

import Global
import com.server.croniot.config.Secrets
import com.server.croniot.controllers.AccountController
import com.server.croniot.controllers.DeviceController
import com.server.croniot.controllers.DeviceLogConfigController
import com.server.croniot.controllers.DeviceLogController
import com.server.croniot.controllers.FeatureFlagController
import com.server.croniot.controllers.SensorTypeController
import com.server.croniot.controllers.TaskController
import com.server.croniot.controllers.TaskTypeController
import com.server.croniot.data.db.daos.AccountDao
import com.server.croniot.data.db.daos.AccountJooqDaoImpl
import com.server.croniot.data.db.daos.DeviceDao
import com.server.croniot.data.db.daos.DeviceEventDao
import com.server.croniot.data.db.daos.DeviceEventJooqDaoImpl
import com.server.croniot.data.db.daos.DeviceJooqDaoImpl
import com.server.croniot.data.db.daos.DeviceLogConfigDao
import com.server.croniot.data.db.daos.DeviceLogConfigJooqDaoImpl
import com.server.croniot.data.db.daos.DeviceLogDao
import com.server.croniot.data.db.daos.DeviceLogJooqDaoImpl
import com.server.croniot.data.db.daos.DeviceTokenDao
import com.server.croniot.data.db.daos.DeviceTokenJooqDaoImpl
import com.server.croniot.data.db.daos.FeatureFlagDao
import com.server.croniot.data.db.daos.FeatureFlagJooqDaoImpl
import com.server.croniot.data.db.daos.FirmwareDao
import com.server.croniot.data.db.daos.FirmwareJooqDaoImpl
import com.server.croniot.data.db.daos.OtaHistoryDao
import com.server.croniot.data.db.daos.OtaHistoryJooqDaoImpl
import com.server.croniot.data.db.daos.IngestBatchDao
import com.server.croniot.data.db.daos.IngestBatchJooqDaoImpl
import com.server.croniot.data.db.daos.ParameterTaskDao
import com.server.croniot.data.db.daos.ParameterTaskDaoJooqImpl
import com.server.croniot.data.db.daos.RefreshTokenDao
import com.server.croniot.data.db.daos.RefreshTokenDaoImpl
import com.server.croniot.data.db.daos.SensorDataDao
import com.server.croniot.data.db.daos.SensorDataJooqDaoImpl
import com.server.croniot.data.db.daos.SensorTypeDao
import com.server.croniot.data.db.daos.SensorTypeJooqDaoImpl
import com.server.croniot.data.db.daos.TaskDao
import com.server.croniot.data.db.daos.TaskDaoJooqImpl
import com.server.croniot.data.db.daos.TaskStateInfoDao
import com.server.croniot.data.db.daos.TaskStateInfoDaoJooqImpl
import com.server.croniot.data.db.daos.TaskTypeDao
import com.server.croniot.data.db.daos.TaskTypeDaoJooqImpl
import com.server.croniot.data.repositories.AccountRepository
import com.server.croniot.data.repositories.DeviceEventRepository
import com.server.croniot.data.repositories.DeviceLogConfigRepository
import com.server.croniot.data.repositories.DeviceLogRepository
import com.server.croniot.data.repositories.DeviceRepository
import com.server.croniot.data.repositories.DeviceTokenRepository
import com.server.croniot.data.repositories.FeatureFlagRepository
import com.server.croniot.data.repositories.SensorDataRepository
import com.server.croniot.data.repositories.SensorTypeRepository
import com.server.croniot.data.repositories.TaskRepository
import com.server.croniot.data.repositories.TaskTypeRepository
import com.server.croniot.http.SensorsDataController
import com.server.croniot.mqtt.SensorInterestRegistry
import com.server.croniot.livelog.LiveLogBus
import com.server.croniot.ota.MqttOtaRequestPublisher
import com.server.croniot.ota.OtaRequestPublisher
import com.server.croniot.services.AccountService
import com.server.croniot.services.DeviceLogConfigService
import com.server.croniot.services.DeviceLogService
import com.server.croniot.services.DeviceService
import com.server.croniot.services.FeatureFlagService
import com.server.croniot.services.SensorTypeService
import com.server.croniot.services.TaskService
import com.server.croniot.services.TaskTypeService
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dagger.Module
import dagger.Provides
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import javax.inject.Singleton
import javax.sql.DataSource

@Module
class AppModule {

    @Provides
    @Singleton
    fun provideSecrets(): Secrets = Global.secrets

    @Provides
    @Singleton
    fun provideDataSource(): DataSource {
        val secrets = Global.secrets
        val config = HikariConfig().apply {
            jdbcUrl = secrets.databaseUrl
            username = secrets.databaseUser
            password = secrets.databasePassword

            maximumPoolSize = secrets.dbPoolMaxSize
            minimumIdle = secrets.dbPoolMinIdle
            idleTimeout = 30_000
            maxLifetime = 30 * 60_000
            connectionTimeout = 10_000

            poolName = "croniot-hikari"
        }

        return HikariDataSource(config)
    }

    @Provides
    @Singleton
    fun provideDslContext(dataSource: DataSource): DSLContext {
        return DSL.using(dataSource, SQLDialect.POSTGRES)
    }

    // Same instance the Logback appender publishes to (it is created by
    // Logback, outside Dagger), hence `shared` instead of a new one.
    @Provides
    @Singleton
    fun provideLiveLogBus(): LiveLogBus = LiveLogBus.shared

    // --- Controllers ---

    @Provides
    @Singleton
    fun provideAccountController(accountService: AccountService): AccountController {
        return AccountController(accountService)
    }

    @Provides
    @Singleton
    fun provideDeviceController(deviceService: DeviceService): DeviceController {
        return DeviceController(deviceService)
    }

    @Provides
    @Singleton
    fun provideSensorTypeController(sensorTypeService: SensorTypeService): SensorTypeController {
        return SensorTypeController(sensorTypeService)
    }

    @Provides
    @Singleton
    fun provideTaskTypeController(taskTypeService: TaskTypeService): TaskTypeController {
        return TaskTypeController(taskTypeService)
    }

    @Provides
    @Singleton
    fun provideDeviceLogConfigController(deviceLogConfigService: DeviceLogConfigService): DeviceLogConfigController {
        return DeviceLogConfigController(deviceLogConfigService)
    }

    @Provides
    @Singleton
    fun provideDeviceLogController(deviceLogService: DeviceLogService): DeviceLogController {
        return DeviceLogController(deviceLogService)
    }

    @Provides
    @Singleton
    fun provideTaskController(
        taskService: TaskService,
        taskTypeService: TaskTypeService,
        deviceService: DeviceService,
        taskRepository: TaskRepository,
        applicationScope: ApplicationScope,
    ): TaskController {
        return TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)
    }

    @Provides
    @Singleton
    fun provideSensorsDataController(
        deviceService: DeviceService,
        applicationScope: ApplicationScope,
        interest: SensorInterestRegistry,
    ): SensorsDataController {
        return SensorsDataController(deviceService, applicationScope, interest)
    }

    @Provides
    @Singleton
    fun provideSensorInterestRegistry(): SensorInterestRegistry = SensorInterestRegistry()

    // --- DAOs ---

    @Provides @Singleton
    fun provideAccountDao(dsl: DSLContext): AccountDao =
        AccountJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideDeviceDao(dsl: DSLContext): DeviceDao =
        DeviceJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideDeviceTokenDao(dsl: DSLContext): DeviceTokenDao =
        DeviceTokenJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideSensorTypeDao(dsl: DSLContext): SensorTypeDao =
        SensorTypeJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideTaskTypeDao(dsl: DSLContext): TaskTypeDao =
        TaskTypeDaoJooqImpl(dsl)

    @Provides @Singleton
    fun provideTaskDao(dsl: DSLContext): TaskDao =
        TaskDaoJooqImpl(dsl)

    @Provides @Singleton
    fun provideParameterTaskDao(dsl: DSLContext): ParameterTaskDao =
        ParameterTaskDaoJooqImpl(dsl)

    @Provides @Singleton
    fun provideTaskStateInfoDao(dsl: DSLContext): TaskStateInfoDao =
        TaskStateInfoDaoJooqImpl(dsl)

    @Provides @Singleton
    fun provideRefreshTokenDao(dsl: DSLContext): RefreshTokenDao =
        RefreshTokenDaoImpl(dsl)

    @Provides @Singleton
    fun provideDeviceLogConfigDao(dsl: DSLContext): DeviceLogConfigDao =
        DeviceLogConfigJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideFirmwareDao(dsl: DSLContext): FirmwareDao =
        FirmwareJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideOtaHistoryDao(dsl: DSLContext): OtaHistoryDao =
        OtaHistoryJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideOtaRequestPublisher(): OtaRequestPublisher = MqttOtaRequestPublisher()

    @Provides @Singleton
    fun provideDeviceLogDao(dsl: DSLContext): DeviceLogDao =
        DeviceLogJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideDeviceEventDao(dsl: DSLContext): DeviceEventDao =
        DeviceEventJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideSensorDataDao(dsl: DSLContext): SensorDataDao =
        SensorDataJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideIngestBatchDao(dsl: DSLContext): IngestBatchDao =
        IngestBatchJooqDaoImpl(dsl)

    // --- Repositories ---

    @Provides
    @Singleton
    fun provideAccountRepository(
        accountDao: AccountDao,
        deviceDao: DeviceDao,
        sensorTypeDao: SensorTypeDao,
        taskTypeDao: TaskTypeDao
    ): AccountRepository {
        return AccountRepository(accountDao, deviceDao, sensorTypeDao, taskTypeDao)
    }

    @Provides
    @Singleton
    fun provideDeviceRepository(deviceDao: DeviceDao): DeviceRepository {
        return DeviceRepository(deviceDao)
    }

    @Provides
    @Singleton
    fun provideDeviceTokenRepository(deviceTokenDao: DeviceTokenDao): DeviceTokenRepository {
        return DeviceTokenRepository(deviceTokenDao)
    }

    @Provides
    @Singleton
    fun provideSensorTypeRepository(sensorTypeDao: SensorTypeDao): SensorTypeRepository {
        return SensorTypeRepository(sensorTypeDao)
    }

    @Provides
    @Singleton
    fun provideTaskTypeRepository(taskTypeDao: TaskTypeDao, parameterTaskDao: ParameterTaskDao): TaskTypeRepository {
        return TaskTypeRepository(taskTypeDao, parameterTaskDao)
    }

    @Provides
    @Singleton
    fun provideDeviceLogConfigRepository(deviceLogConfigDao: DeviceLogConfigDao): DeviceLogConfigRepository {
        return DeviceLogConfigRepository(deviceLogConfigDao)
    }

    @Provides
    @Singleton
    fun provideDeviceLogRepository(deviceLogDao: DeviceLogDao): DeviceLogRepository {
        return DeviceLogRepository(deviceLogDao)
    }

    @Provides
    @Singleton
    fun provideDeviceEventRepository(deviceEventDao: DeviceEventDao): DeviceEventRepository {
        return DeviceEventRepository(deviceEventDao)
    }

    @Provides
    @Singleton
    fun provideSensorDataRepository(sensorDataDao: SensorDataDao): SensorDataRepository {
        return SensorDataRepository(sensorDataDao)
    }

    @Provides @Singleton
    fun provideFeatureFlagDao(dsl: DSLContext): FeatureFlagDao =
        FeatureFlagJooqDaoImpl(dsl)

    @Provides @Singleton
    fun provideFeatureFlagRepository(dao: FeatureFlagDao): FeatureFlagRepository =
        FeatureFlagRepository(dao)

    @Provides @Singleton
    fun provideFeatureFlagController(service: FeatureFlagService): FeatureFlagController =
        FeatureFlagController(service)
}
