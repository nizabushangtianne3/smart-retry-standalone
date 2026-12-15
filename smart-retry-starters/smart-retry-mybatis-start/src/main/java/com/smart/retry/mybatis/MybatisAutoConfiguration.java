package com.smart.retry.mybatis;


import com.smart.retry.common.*;
import com.smart.retry.common.utils.IpUtils;
import com.smart.retry.core.CommonConfiguration;
import com.smart.retry.core.HeartbeatContainer;
import com.smart.retry.core.SimpleContainer;
import com.smart.retry.core.SimpleRetryTaskOperator;
import com.smart.retry.core.config.SmartExecutorConfigure;
import com.smart.retry.mybatis.access.MybatisAccess;
import com.smart.retry.mybatis.config.SmartConfigure;
import com.smart.retry.mybatis.dao.RetryShardingDao;
import com.smart.retry.mybatis.dao.RetryTaskDao;
import com.smart.retry.mybatis.heart.MybatisHeart;
import com.smart.retry.mybatis.repo.RetryShardingRepo;
import com.smart.retry.mybatis.repo.RetryTaskRepo;
import com.smart.retry.mybatis.repo.impl.RetryShardingRepoImpl;
import com.smart.retry.mybatis.repo.impl.RetryTaskRepoImpl;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.mapper.MapperScannerConfigurer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Role;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import javax.sql.DataSource;
import java.util.UUID;
/**
 * @author gwq
 */
@AutoConfiguration
@EnableConfigurationProperties(value = {SmartConfigure.class})
@ConditionalOnProperty(prefix = "spring.smart-retry.mybatis", name = "enabled",  matchIfMissing = true)
public class MybatisAutoConfiguration extends CommonConfiguration
        implements ApplicationContextAware , EnvironmentAware {

    private static final Logger LOGGER = LoggerFactory.getLogger(MybatisAutoConfiguration.class);

    private ApplicationContext applicationContext;

    private Environment environment;

    private String instanceId;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
        this.applicationContext = applicationContext;
    }

    @Bean
    public MapperScannerConfigurer smartRetryMapperScannerConfigurer() {
        MapperScannerConfigurer scannerConfigurer = new MapperScannerConfigurer();
        //scannerConfigurer.setSqlSessionFactory(smartRetrySqlSessionFactory);
        scannerConfigurer.setSqlSessionFactoryBeanName("smartRetrySqlSessionFactory"); // 设置 SqlSessionFactoryBean 的名称
        scannerConfigurer.setBasePackage("com.smart.retry.mybatis.dao"); // 设置你的 mapper 接口所在的包
        return scannerConfigurer;
    }
    @Bean("smartRetrySqlSessionFactory")
    public SqlSessionFactory smartRetrySqlSessionFactory(SmartConfigure smartConfigure)
            throws Exception {
        SqlSessionFactoryBean sqlSessionFactoryBean = new SqlSessionFactoryBean();
        
        if (smartConfigure == null || smartConfigure.getDatasource() == null) {
            throw new IllegalArgumentException("spring.smart-retry.mybatis.datasource is not configured. " +
                    "Please configure 'spring.smart-retry.mybatis.datasource' property.");
        }
        
        DataSource dataSource = (DataSource) applicationContext.getBean(smartConfigure.getDatasource());

        sqlSessionFactoryBean.setDataSource(dataSource);
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        DatabaseType dbType = DatabaseType.fromDataSource(dataSource);

        if (dbType.getResource() == null) {
            throw new IllegalArgumentException("Database type '" + dbType.getName() + "' is not supported. " +
                    "Supported types: " + DatabaseType.MYSQL.getName() + ", " + 
                    DatabaseType.POSTGRESQL.getName() + ", " + DatabaseType.ORACLE.getName());
        }

        Resource resource = resolver.getResource(dbType.getResource());
        sqlSessionFactoryBean.setConfigLocation(resource);
        return sqlSessionFactoryBean.getObject();
    }



    @Bean
    public RetryShardingRepo retryShardingRepo(RetryShardingDao retryShardingDao) {
        return new RetryShardingRepoImpl(retryShardingDao);

    }

    @Bean
    public RetryTaskHeart retryTaskHeart(RetryShardingRepo retryShardingRepo, SmartExecutorConfigure smartExecutorConfigure) {
        return new MybatisHeart(retryShardingRepo, resolveInstanceId(), smartExecutorConfigure);
    }



    @Bean
    public RetryTaskRepo retryTaskRepo(RetryTaskDao retryTaskDao) {
        return new RetryTaskRepoImpl(retryTaskDao);
    }

    @Bean
    public RetryTaskAccess retryTaskAccess(RetryTaskRepo retryTaskRepo) {
        return new MybatisAccess(retryTaskRepo, resolveInstanceId());
    }

    private String resolveInstanceId() {
        if (instanceId != null) {
            return instanceId;
        }
        String serverPort = environment.getProperty("server.port");
        if (serverPort == null || serverPort.trim().isEmpty()) {
            serverPort = "45678";
        }
        String ip = IpUtils.getIp();
        if (ip == null) {
            throw new IllegalArgumentException("Unable to determine server IP address");
        }
        instanceId = ip + ":" + serverPort + ":" + UUID.randomUUID();
        return instanceId;
    }
    @Bean
    public HeartbeatContainer heartbeatContainer(RetryTaskHeart retryTaskHeart, SmartExecutorConfigure smartExecutorConfigure) {
        LOGGER.info("[MybatisAutoConfiguration#heartbeatContainer] Initializing heartbeat container");
        HeartbeatContainer heartbeatContainer = new HeartbeatContainer(retryTaskHeart);
        heartbeatContainer.start();
        return heartbeatContainer;
    }
    @Bean
    // 原先这里有 @ConditionalOnClass(HeartbeatContainer.class)：HeartbeatContainer 属于
    // 本类直接 import 的编译期强依赖类（上方 heartbeatContainer 就在 new 它），
    // 该条件永远为真，不构成任何保护。留着只会让人误以为创建是有条件保护的。
    public RetryContainer retryContainer(SmartExecutorConfigure smartExecutorConfigure, HeartbeatContainer heartbeatContainer,
                                         RetryConfiguration configuration) {
        LOGGER.info("[MybatisAutoConfiguration#retryContainer] Initializing retry container");
        RetryContainer retryContainer = new SimpleContainer(configuration, smartExecutorConfigure);
        retryContainer.start();
        return retryContainer;
    }

    /**
     * Spring 关闭时依次销毁重试容器与心跳容器。
     *
     * <p>SimpleContainer 的 producer/scheduler/deadLetter 三个线程以及 consumerExecutor
     * 的线程都未设为 daemon，只有静态 shutdown hook 能在 JVM 退出时收拾；HeartbeatContainer
     * 同理。二者只实现自定义的 RetryLifecycle（start/destroy），Spring 的 context.close()
     * 不会调用 destroy()，因此这里显式登记一个带销毁逻辑的 bean。
     *
     * <p>之所以不直接让 SimpleContainer 实现 SmartLifecycle：它的运行状态存放在静态字段
     * （全静态设计，shutdown() 也是 static），而 SmartLifecycle 是实例级契约，
     * isRunning() 会退化成"任一实例反映全局静态状态"的错配。HeartbeatContainer 用的是
     * 实例字段，故可自行实现。
     */
    @Bean
    public SmartLifecycle retryContainerShutdown(RetryContainer retryContainer, HeartbeatContainer heartbeatContainer) {
        return new SmartLifecycle() {
            @Override
            public void start() {
                // 两个容器已由各自的 @Bean 方法启动，此处不再重复 start
            }

            @Override
            public void stop() {
                try {
                    retryContainer.destroy();
                } finally {
                    heartbeatContainer.destroy();
                }
            }

            @Override
            public boolean isRunning() {
                return false;
            }

            /**
             * 取最大 phase：保证是两个容器之后最后一个 stop，避免在它们
             * 仍在输出时提前销毁底层依赖。
             */
            @Override
            public int getPhase() {
                return Integer.MAX_VALUE;
            }
        };
    }


}
