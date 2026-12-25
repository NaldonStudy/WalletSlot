package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** 운영 코드가 "for update" 조회에 건 JDBC 제한 시간을 실행 직전에 기록한다. 쓰는 테스트가 {@code @Import}한다. */
public class LockQueryTimeouts {

    /** 기록한 제한 시간(초). 0이면 제한이 없다. */
    public static final List<Integer> SECONDS = new CopyOnWriteArrayList<>();

    @Bean
    static BeanPostProcessor recordLockQueryTimeout() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof DataSource dataSource)) {
                    return bean;
                }
                return new DelegatingDataSource(dataSource) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        return recording(super.getConnection());
                    }
                };
            }
        };
    }

    private static Connection recording(Connection connection) {
        return proxy(Connection.class, connection, (method, args, result) ->
                method.equals("prepareStatement") && ((String) args[0]).endsWith(" for update")
                        ? recordingStatement((PreparedStatement) result) : result);
    }

    private static PreparedStatement recordingStatement(PreparedStatement statement) {
        return proxy(PreparedStatement.class, statement, (method, args, result) -> {
            if (method.equals("executeQuery")) {
                SECONDS.add(statement.getQueryTimeout());
            }
            return result;
        });
    }

    private interface AfterCall {
        Object apply(String method, Object[] args, Object result) throws SQLException;
    }

    private static <T> T proxy(Class<T> type, T target, AfterCall afterCall) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            try {
                return afterCall.apply(method.getName(), args, method.invoke(target, args));
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }
}
