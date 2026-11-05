package com.safefare.fleet.alarm;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.PasswordPolicy;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AlarmParsingTest {

    @Test
    void syntheticRoutineIdIsDeterministicAndFitsColumn() {
        String a = AlarmService.syntheticId("13526521251", "Overspeed", "2024-01-29 10:00:00");
        String b = AlarmService.syntheticId("13526521251", "Overspeed", "2024-01-29 10:00:00");
        String c = AlarmService.syntheticId("13526521251", "Overspeed", "2024-01-29 10:00:01");
        assertThat(a).isEqualTo(b).isNotEqualTo(c).startsWith("R").hasSize(40);
    }

    @Test
    void parsesVendorStringFields() {
        assertThat(AlarmService.seconds("0s")).isZero();
        assertThat(AlarmService.seconds("125s")).isEqualTo(125);
        assertThat(AlarmService.seconds("-")).isNull();
        assertThat(AlarmService.lonLat("111.409216,43.189065")).containsExactly(111.409216, 43.189065);
        assertThat(AlarmService.lonLat("x,y")).isNull();
        assertThat(AlarmService.lonLat("500,43")).isNull();
        assertThat(AlarmService.parseFloat("47")).isEqualTo(47f);
        assertThat(AlarmService.parseDouble("")).isNull();
    }

    @Test
    void passwordPolicy() {
        assertThatCode(() -> PasswordPolicy.check("Str0ngPassword", "a@b.c", null)).doesNotThrowAnyException();
        for (String bad : new String[]{"short1", "nodigitsatall", "1234567890123", null}) {
            assertThatThrownBy(() -> PasswordPolicy.check(bad, null, null))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PASSWORD_POLICY));
        }
        assertThatThrownBy(() -> PasswordPolicy.check("+9190000001010", null, "+9190000001010"))
                .isInstanceOf(ApiException.class);
    }
}
