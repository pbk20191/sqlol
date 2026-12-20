package org.example.sqlol

import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.context.annotation.Configuration
import org.springframework.data.jpa.repository.config.EnableJpaRepositories

/**
 * JPA 저장소 = sqlol JDBC (`jdbc:sqlite:`, modules/sqlite-jdbc). 데이터소스·방언은 application.properties.
 */
@Configuration
@EnableJpaRepositories(basePackages = ["org.example.sqlol.repository"])
@EntityScan(basePackages = ["org.example.sqlol.models"])
class DataBaseConfig
