package io.dcmknife.core.scp;

import static org.assertj.core.api.Assertions.assertThat;

import io.dcmknife.core.result.KnifeWarning;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class FirewallAdvisorTest {
  static final String JAVA = "C:\\dk\\runtime\\bin\\java.exe";
  static final String ENABLED = """

      HKEY_LOCAL_MACHINE\\SYSTEM\\CurrentControlSet\\Services\\SharedAccess\\Parameters\\FirewallPolicy\\PublicProfile
          EnableFirewall    REG_DWORD    0x1
          DisableNotifications    REG_DWORD    0x0
      """;
  static final String DISABLED = """

      HKEY_LOCAL_MACHINE\\SYSTEM\\CurrentControlSet\\Services\\SharedAccess\\Parameters\\FirewallPolicy\\PublicProfile
          EnableFirewall    REG_DWORD    0x0
      """;
  static final String NO_RULES = """

      HKEY_LOCAL_MACHINE\\SYSTEM\\CurrentControlSet\\Services\\SharedAccess\\Parameters\\FirewallPolicy\\FirewallRules
          {A}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=3389|Name=RDP|
          {B}    REG_SZ    v2.30|Action=Block|Active=TRUE|Dir=In|Protocol=6|LPort=11112|Name=block|
          {C}    REG_SZ    v2.30|Action=Allow|Active=FALSE|Dir=In|Protocol=6|LPort=11112|Name=off|
          {D}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=Out|Protocol=6|LPort=11112|Name=out|
          {E}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=In|Protocol=17|LPort=11112|Name=udp|
          {F}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=In|App=C:\\other\\x.exe|Name=other|
      """;

  static Function<String, String> fakeReg(String profiles, String rules) {
    return key -> key.endsWith("FirewallRules") ? rules : profiles;
  }

  @Test
  void enabledWithoutRuleWarns() {
    var w = FirewallAdvisor.check(JAVA, 11112, fakeReg(ENABLED, NO_RULES));
    assertThat(w).get().extracting(KnifeWarning::code).isEqualTo("FIREWALL_MAY_BLOCK");
    assertThat(w.get().hint()).contains("netsh advfirewall firewall add rule name=\"dcmknife 11112\"")
        .contains("localport=11112");
  }

  @Test
  void allowRuleForPortSuppresses() {
    String rules = NO_RULES + "    {X}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=11112|Name=x|\n";
    assertThat(FirewallAdvisor.check(JAVA, 11112, fakeReg(ENABLED, rules))).isEmpty();
  }

  @Test
  void allowRuleForPortRangeSuppresses() {
    String rules = "    {X}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=11000-12000|Name=x|\n";
    assertThat(FirewallAdvisor.check(JAVA, 11112, fakeReg(ENABLED, rules))).isEmpty();
  }

  @Test
  void allowRuleForProgramSuppresses() {
    String rules = "    {X}    REG_SZ    v2.30|Action=Allow|Active=TRUE|Dir=In|App=c:\\DK\\runtime\\bin\\java.exe|Name=x|\n";
    assertThat(FirewallAdvisor.check(JAVA, 11112, fakeReg(ENABLED, rules))).isEmpty();
  }

  @Test
  void disabledFirewallNoWarning() {
    assertThat(FirewallAdvisor.check(JAVA, 11112, fakeReg(DISABLED, NO_RULES))).isEmpty();
  }

  @Test
  void parsing() {
    assertThat(FirewallAdvisor.parseProfilesEnabled(ENABLED)).isTrue();
    assertThat(FirewallAdvisor.parseProfilesEnabled(DISABLED)).isFalse();
    assertThat(FirewallAdvisor.parseRules(NO_RULES)).hasSize(6);
  }
}
