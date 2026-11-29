package io.jenkins.plugins.slurm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.slurm.client.SlurmApiVersion;
import java.net.URL;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

/** The REST API version dropdown follows the same access rules as the rest of the cloud form. */
@WithJenkins
class SlurmCloudApiVersionItemsTest {

    private static final String FILL_URL = "descriptorByName/io.jenkins.plugins.slurm.SlurmCloud/fillApiVersionItems";

    private static void secure(JenkinsRule j) {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader"));
    }

    @Test
    void administratorGetsAutoDetectAndEverySupportedVersion(JenkinsRule j) {
        secure(j);
        SlurmCloud.DescriptorImpl descriptor = j.jenkins.getDescriptorByType(SlurmCloud.DescriptorImpl.class);

        try (ACLContext ignored =
                ACL.as2(User.getOrCreateByIdOrFullName("admin").impersonate2())) {
            ListBoxModel items = descriptor.doFillApiVersionItems();

            assertEquals(1 + SlurmApiVersion.values().length, items.size());
            assertEquals("", items.get(0).value, "the first entry is auto-detect");
            assertEquals(SlurmApiVersion.newestFirst().get(0).getWireName(), items.get(1).value);
        }
    }

    @Test
    void userWithoutManagePermissionIsDenied(JenkinsRule j) {
        secure(j);
        SlurmCloud.DescriptorImpl descriptor = j.jenkins.getDescriptorByType(SlurmCloud.DescriptorImpl.class);

        try (ACLContext ignored =
                ACL.as2(User.getOrCreateByIdOrFullName("reader").impersonate2())) {
            assertThrows(AccessDeniedException.class, descriptor::doFillApiVersionItems);
        }
    }

    @Test
    void getIsRejectedAndPostIsAccepted(JenkinsRule j) throws Exception {
        secure(j);
        URL url = new URL(j.getURL(), FILL_URL);

        try (JenkinsRule.WebClient admin = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            admin.login("admin");

            assertEquals(
                    405,
                    admin.getPage(new WebRequest(url, HttpMethod.GET))
                            .getWebResponse()
                            .getStatusCode(),
                    "the dropdown must not be reachable with GET");

            WebRequest post = new WebRequest(url, HttpMethod.POST);
            admin.addCrumb(post);
            org.htmlunit.WebResponse response = admin.getPage(post).getWebResponse();
            assertEquals(200, response.getStatusCode());
            assertTrue(response.getContentAsString().contains(SlurmApiVersion.V0_0_46.getWireName()));
        }
    }

    @Test
    void readerIsForbiddenOverHttp(JenkinsRule j) throws Exception {
        secure(j);

        try (JenkinsRule.WebClient reader = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            reader.login("reader");
            WebRequest post = new WebRequest(new URL(j.getURL(), FILL_URL), HttpMethod.POST);
            reader.addCrumb(post);

            assertEquals(403, reader.getPage(post).getWebResponse().getStatusCode());
        }
    }
}
