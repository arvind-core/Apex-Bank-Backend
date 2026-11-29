package com.apexbank.modules.auth.application;

import com.apexbank.shared.email.EmailSender;
import jakarta.mail.Session;
import org.springframework.mail.javamail.JavaMailSender;

public class SmtpDependentApplicationFixture {

    private EmailSender emailSender;

    private JavaMailSender javaMailSender;

    private Session mailSession;
}