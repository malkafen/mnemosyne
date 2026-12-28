package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.Error;
import org.libvirt.LibvirtException;
import org.mockito.MockedStatic;

class SandboxInspectTest {
  private static final Lease LEASE = SandboxCliTest.L;
  private static final String XML =
      "<domain><name>%s</name><uuid>%s</uuid>%s</domain>"
          .formatted(LEASE.id(), LEASE.uuid(), LEASE.metadata())
          .replace("owner=\"ci\"", "owner=\"ci-lab\"")
          .replace("pool=\"images\"", "pool=\"lab-images\"");
  private final Domain target = mock(Domain.class);
  private final Domain other = mock(Domain.class);
  private MockedStatic<Hypervisor> hypervisor;
  private Connect conn;

  @BeforeEach
  void setup() throws Exception {
    hypervisor = mockStatic(Hypervisor.class);
    conn = SandboxCliTest.connect(hypervisor);
    when(conn.domainLookupByUUIDString(LEASE.uuid())).thenReturn(target);
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {other, target});
    when(target.getUUIDString()).thenReturn(LEASE.uuid());
    when(target.isPersistent()).thenReturn(1);
    when(target.isActive()).thenReturn(1);
    when(target.getXMLDesc(anyInt())).thenReturn(XML);
  }

  @AfterEach
  void close() {
    hypervisor.close();
  }

  private String inspect(int status, String field) throws Exception {
    var stdout = System.out;
    var stderr = System.err;
    var output = new ByteArrayOutputStream();
    try (var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
      System.setOut(stream);
      System.setErr(stream);
      assertEquals(status, SandboxCli.execute("-f", SandboxCliTest.FILE, "inspect", LEASE.id()));
      verify(conn).domainLookupByUUIDString(LEASE.uuid());
      verify(conn, never()).listAllDomains(anyInt());
      verifyNoInteractions(other);
      return new ObjectMapper().readTree(output.toByteArray()).path(field).asText();
    } finally {
      System.setOut(stdout);
      System.setErr(stderr);
    }
  }

  @ParameterizedTest
  @CsvSource({"1,false,running", "0,false,stopped", "1,true,expired", "0,true,expired"})
  void onlyReadsTheRequestedDefinitions(int active, boolean expired, String status)
      throws Exception {
    when(target.isActive()).thenReturn(active);
    if (!expired)
      when(target.getXMLDesc(anyInt()))
          .thenReturn(XML.replace("expires=\"70\"", "expires=\"4102444800\""));
    assertEquals(status, inspect(0, "status"));
    verify(target).getXMLDesc(Domain.XMLFlags.INACTIVE);
    verify(target, times(active)).getXMLDesc(0);
    verify(target).free();
  }

  @Test
  void aMissingIdNeedsNoDomainXml() throws Exception {
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {other});
    var failure = mock(LibvirtException.class);
    var details = mock(Error.class);
    when(details.getCode()).thenReturn(Error.ErrorNumber.VIR_ERR_NO_DOMAIN);
    when(failure.getError()).thenReturn(details);
    when(conn.domainLookupByUUIDString(LEASE.uuid())).thenThrow(failure);
    assertEquals("Sandbox not found in this profile", inspect(2, "message"));
    verifyNoInteractions(target);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ci-lab", "lab-images", "lab-net", "mnemosyne-sandbox"})
  void rejectsDomainsOutsideTheProfile(String value) throws Exception {
    when(target.getXMLDesc(anyInt())).thenReturn(XML.replace(value, "other"));
    assertEquals("Sandbox not found in this profile", inspect(2, "message"));
    verify(target).free();
  }

  @ParameterizedTest
  @ValueSource(strings = {"ci-lab", "mnemosyne-sandbox"})
  void rejectsConflictingLeases(String value) throws Exception {
    when(target.getXMLDesc(0)).thenReturn(XML.replace(value, "other"));
    assertEquals("Active and persistent leases disagree", inspect(1, "message"));
    verify(target).free();
  }

  @Test
  void checksTheDomainUuid() throws Exception {
    when(target.getUUIDString()).thenReturn(Lease.uuid("sb-" + "a".repeat(32)));
    assertEquals("Unexpected sandbox UUID", inspect(1, "message"));
    verify(target).free();
  }
}
