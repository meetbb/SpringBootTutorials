package com.sunbreathingcode.soft_delete;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Native queries ignore @SQLRestriction. This turns the review rule
 * "every native query must handle deleted_at explicitly" into a failing build.
 * It is a heuristic (the text must mention deleted_at), not a SQL parser.
 */
@SpringBootTest
class NativeQueryGuardTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void everyNativeQueryMentionsDeletedAt() {
        List<String> offenders = new ArrayList<>();
        int scanned = 0;

        for (Object repository : context.getBeansOfType(Repository.class).values()) {
            for (Class<?> type : AopProxyUtils.proxiedUserInterfaces(repository)) {
                for (Method method : type.getDeclaredMethods()) {
                    Query query = method.getAnnotation(Query.class);
                    if (query != null && query.nativeQuery()) {
                        scanned++;
                        if (!query.value().toLowerCase().contains("deleted_at")) {
                            offenders.add(type.getSimpleName() + "." + method.getName());
                        }
                    }
                }
            }
        }

        assertThat(scanned).as("the guard must actually find native queries").isPositive();
        assertThat(offenders)
                .as("Native queries ignore @SQLRestriction. Each one must handle deleted_at explicitly")
                .isEmpty();
    }
}
