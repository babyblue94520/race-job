package pers.clare.racejob.impl;

import org.junit.jupiter.api.Test;
import pers.clare.racejob.exception.RaceJobException;
import pers.clare.racejob.vo.RaceJobKey;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLTimeoutException;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcRaceJobStoreTimeoutTest {
    private final DataSource dataSource = mock(DataSource.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final RaceJobKey jobKey = new RaceJobKey("billing", "close");

    @Test
    void appliesThreeSecondsToBothAcquisitionPathsAndLockReclaim() throws Exception {
        mockConnection();
        var store = new JdbcRaceJobStoreImpl(dataSource);

        store.compete("scheduler", jobKey, 100L, 90L);
        store.compete("scheduler", jobKey, 90L);
        store.release("scheduler", jobKey, 100L);

        var order = inOrder(statement);
        for (int i = 0; i < 3; i++) {
            order.verify(statement).setQueryTimeout(3);
            order.verify(statement).executeUpdate();
        }
    }

    @Test
    void propagatesQueryTimeoutWithOriginalCause() throws Exception {
        mockConnection();
        var store = new JdbcRaceJobStoreImpl(dataSource, 5);
        var timeout = new SQLTimeoutException();
        when(statement.executeUpdate()).thenThrow(timeout);

        var exception = assertThrows(RaceJobException.class, () -> store.compete("scheduler", jobKey, 90L));

        assertSame(timeout, exception.getCause());
        verify(statement).setQueryTimeout(5);
    }

    @Test
    void skipsSettingTimeoutWhenDisabled() throws Exception {
        mockConnection();
        new JdbcRaceJobStoreImpl(dataSource, 0).compete("scheduler", jobKey, 90L);

        verify(statement, never()).setQueryTimeout(org.mockito.ArgumentMatchers.anyInt());
        verify(statement).executeUpdate();
    }

    private void mockConnection() throws Exception {
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
    }
}
