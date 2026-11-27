package com.sp.gateway.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * JdbcTemplate 配置。
 *
 * DataSource 由 spring-boot-starter-jdbc 的 DataSourceAutoConfiguration
 * 根据 spring.datasource.* 自动创建，无需在此重复定义。
 *
 * 这里提供两个语义分离的 JdbcTemplate（指向同一 DataSource）：
 * - configJdbcTemplate：读取配置表 SP_METHOD_CONFIG / SP_PARAM_DEF
 * - procedureJdbcTemplate：执行存储过程
 * 二者职责清晰，也为将来拆分数据源留出空间。
 */
@Configuration
@EnableConfigurationProperties(SpGatewayProperties.class)
public class SpDataSourceConfig {

    @Bean
    public JdbcTemplate configJdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean
    public JdbcTemplate procedureJdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}
