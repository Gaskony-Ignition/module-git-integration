package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.tags.config.TagConfigurationModel;
import com.inductiveautomation.ignition.common.tags.config.model.TagConfigQuery;
import com.inductiveautomation.ignition.common.tags.model.TagPath;
import com.inductiveautomation.ignition.common.tags.model.TagProvider;
import com.inductiveautomation.ignition.common.tags.paths.BasicTagPath;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The tag snapshot's read on Ignition 2027 (GitTagManager.readConfigs and its byQuery path), run
 * against the 2027.2.0-beta4 SDK: the module's classes, compiled against the 8.3 SDK, call 8.3's
 * {@code getTagConfigsAsync(List, boolean, boolean)}, which 2027's {@code TagProvider} does not have,
 * so the JVM throws {@code NoSuchMethodError} as it does on a 2027 gateway, and the 2027 query is
 * built by reflection on the real {@code TagConfigQuery}. A wrong builder method name fails here.
 */
class GitTagManager2027Test {

    /** A 2027 TagProvider that records each call and answers getTagConfigsAsync(TagConfigQuery). */
    private static TagProvider provider(List<Method> calls, List<Object> queries,
                                        CompletableFuture<List<TagConfigurationModel>> answer) {
        return (TagProvider) Proxy.newProxyInstance(TagProvider.class.getClassLoader(),
                new Class<?>[] {TagProvider.class}, (proxy, m, args) -> {
                    calls.add(m);
                    if (m.getName().equals("getTagConfigsAsync") && args.length == 1) {
                        queries.add(args[0]);
                        return answer;
                    }
                    throw new UnsupportedOperationException(m.toString());
                });
    }

    @Test
    void theSdkIsIgnition2027s() {
        // The 8.3 form is gone and the query form is there: this classpath is 2027's.
        assertThat(List.of(TagProvider.class.getMethods()))
                .filteredOn(m -> m.getName().equals("getTagConfigsAsync"))
                .extracting(m -> List.of(m.getParameterTypes()))
                .containsExactly(List.of(TagConfigQuery.class));
    }

    @Test
    void readConfigsAsksTheProviderWithARecursiveLocalPropertiesQueryForThePaths() throws Exception {
        List<Method> calls = new ArrayList<>();
        List<Object> queries = new ArrayList<>();
        CompletableFuture<List<TagConfigurationModel>> answer = CompletableFuture.completedFuture(List.of());
        List<TagPath> paths = List.of(new BasicTagPath("default"), new BasicTagPath("other"));

        CompletableFuture<List<TagConfigurationModel>> got =
                GitTagManager.readConfigs(provider(calls, queries, answer), paths);

        assertThat(got).isSameAs(answer);
        assertThat(calls).hasSize(1);
        assertThat(queries).singleElement().isInstanceOf(TagConfigQuery.class);
        TagConfigQuery q = (TagConfigQuery) queries.get(0);
        assertThat(q.tagPaths()).isEqualTo(paths);
        assertThat(q.recursive()).isTrue();
        assertThat(q.localPropsOnly()).isTrue();
    }
}
