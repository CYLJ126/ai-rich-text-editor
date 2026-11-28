/**
 * 独立 MyBatis 同库事务适配器。阻塞 JDBC 操作在调用方提供的有界 Scheduler 上执行；
 * 每次订阅在同一工作线程完成整个 Spring 事务。使用独立配置的 Mapper 和事务边界。
 */
package com.arte.ai.persistence.mybatis;
