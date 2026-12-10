package com.apexbank.modules.auth.domain;

import com.apexbank.shared.email.EmailSender;
import org.springframework.mail.javamail.JavaMailSender;

public class EmailDependentDomainFixture {

    private EmailSender emailSender;

    private JavaMailSender javaMailSender;
}