package com.techkinglabs.playground.command;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class CommandParserTest {

    @Test
    void parsesLogin() {
        assertEquals(new Command.Login("jozef"), CommandParser.parse("LOGIN(jozef)"));
    }

    @Test
    void parsesLogoutAndDataModify() {
        assertEquals(new Command.Logout("anna"), CommandParser.parse("LOGOUT(anna)"));
        assertEquals(new Command.DataModify("anna"), CommandParser.parse("DATA_MODIFY(anna)"));
    }

    @Test
    void parsesStatsAndExit() {
        assertEquals(new Command.Stats(), CommandParser.parse("STATS()"));
        assertEquals(new Command.Exit(), CommandParser.parse("EXIT()"));
    }

    @Test
    void trimsSurroundingWhitespace() {
        assertEquals(new Command.Login("jozef"), CommandParser.parse("  LOGIN(jozef)  "));
        assertEquals(new Command.Stats(), CommandParser.parse("STATS( )"));
    }

    @Test
    void userIdIsCaseSensitive() {
        assertEquals(new Command.Login("Jozef"), CommandParser.parse("LOGIN(Jozef)"));
        assertEquals(new Command.Login("jozef"), CommandParser.parse("LOGIN(jozef)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "   ", "LOGIN()", "LOGIN(jo zef)", "LOGIN(jozef",
            "login(jozef)", "Login(jozef)", "LOGIN(jozef) extra",
            "STATS(jozef)", "EXIT(jozef)", "FOO(bar)", "LOGIN", "DATA_MODIFY()"
    })
    void invalidLinesBecomeInvalidCommands(String line) {
        Command command = CommandParser.parse(line);
        assertInstanceOf(Command.Invalid.class, command,
                "expected Invalid for: '" + line + "'");
    }

    @Test
    void nullLineIsInvalidNotAnException() {
        assertInstanceOf(Command.Invalid.class, CommandParser.parse(null));
    }
}
