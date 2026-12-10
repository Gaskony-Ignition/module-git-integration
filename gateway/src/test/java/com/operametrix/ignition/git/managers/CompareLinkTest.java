package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CompareLinkTest {

    @Test
    void githubCompareFromHttpsAndScpRemotes() {
        for (String uri : List.of("https://github.com/acme/site.git", "git@github.com:acme/site.git",
                "ssh://git@github.com/acme/site", "ssh://git@ssh.github.com:443/acme/site.git")) {
            CompareLink.Link l = CompareLink.build(uri, List.of(), "main", "feature/tags", "Add tag", "- Add tag");
            assertThat(l.url()).isEqualTo("https://github.com/acme/site/compare/main...feature/tags?expand=1"
                    + "&title=Add%20tag&body=-%20Add%20tag");
        }
    }

    @Test
    void enterpriseHostNeedsToBeListed() {
        assertThat(CompareLink.build("https://git.corp.example/a/b.git", List.of(), "main", "x", "t", "b").url()).isNull();
        assertThat(CompareLink.build("https://git.corp.example/a/b.git", List.of("git.corp.example"), "main", "x", "t", "b")
                .url()).startsWith("https://git.corp.example/a/b/compare/main...x?expand=1");
    }

    @Test
    void gitlabAndBitbucketShapes() {
        assertThat(CompareLink.build("https://gitlab.com/g/sub/p.git", List.of(), "master", "fix", "T", "B").url())
                .isEqualTo("https://gitlab.com/g/sub/p/-/merge_requests/new?merge_request%5Bsource_branch%5D=fix"
                        + "&merge_request%5Btarget_branch%5D=master&merge_request%5Btitle%5D=T"
                        + "&merge_request%5Bdescription%5D=B");
        assertThat(CompareLink.build("git@bitbucket.org:w/r.git", List.of(), "main", "fix", "T", "B").url())
                .isEqualTo("https://bitbucket.org/w/r/pull-requests/new?source=fix&dest=main");
    }

    @Test
    void localPathHasNoLink() {
        CompareLink.Link l = CompareLink.build("/srv/git/site.git", List.of(), "main", "x", "t", "b");
        assertThat(l.url()).isNull();
        assertThat(l.reason()).isNotBlank();
    }

    @Test
    void bodyIsCapped() {
        String body = CompareLink.bodyOf(java.util.Collections.nCopies(500, "a fairly long commit subject line here"));
        assertThat(body.length()).isLessThanOrEqualTo(4000);
    }
}
