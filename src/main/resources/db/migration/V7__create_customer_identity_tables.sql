ALTER TABLE user_account
    ADD CONSTRAINT uk_user_account_id_role
        UNIQUE (id, role);

CREATE TABLE customer
(
    id                UUID NOT NULL,
    user_account_id   UUID NOT NULL,

    user_account_role VARCHAR(32)
        GENERATED ALWAYS AS ('CUSTOMER'::VARCHAR(32)
)
    STORED NOT NULL,

full_name VARCHAR(150) NOT NULL,
date_of_birth DATE NOT NULL,
email VARCHAR(254) NOT NULL,
phone_number TEXT NOT NULL,

address_line1 VARCHAR(255) NOT NULL,
address_line2 VARCHAR(255),
city VARCHAR(100) NOT NULL,
state VARCHAR(100) NOT NULL,
postal_code VARCHAR(32) NOT NULL,
country VARCHAR(2) NOT NULL,

telegram_chat_id BIGINT,
profile_photo_object_key TEXT,
nickname VARCHAR(150),

created_at TIMESTAMPTZ NOT NULL,
updated_at TIMESTAMPTZ NOT NULL,

CONSTRAINT pk_customer
    PRIMARY KEY (id),

CONSTRAINT fk_customer_user_account
    FOREIGN KEY (user_account_id, user_account_role)
    REFERENCES user_account (id, role),

CONSTRAINT uk_customer_user_account_id
    UNIQUE (user_account_id),

CONSTRAINT uk_customer_phone_number
    UNIQUE (phone_number),

CONSTRAINT uk_customer_telegram_chat_id
    UNIQUE (telegram_chat_id),

CONSTRAINT chk_customer_full_name_not_blank
    CHECK (full_name ~ '[^[:space:]]'),

CONSTRAINT chk_customer_date_of_birth
    CHECK (
        isfinite(date_of_birth)
        AND date_of_birth <=
            (created_at AT TIME ZONE 'UTC')::DATE
    ),

CONSTRAINT chk_customer_email
    CHECK (
        email ~ '^[^@[:space:][:cntrl:]]+@[^@[:space:][:cntrl:]]+$'
    ),

CONSTRAINT chk_customer_phone_number
    CHECK (
        LENGTH(phone_number) = 10
        AND phone_number COLLATE "C"
            ~ '^[6789][0123456789]{9}$'
    ),

CONSTRAINT chk_customer_address_line1_not_blank
    CHECK (address_line1 ~ '[^[:space:]]'),

CONSTRAINT chk_customer_address_line2_not_blank
    CHECK (
        address_line2 IS NULL
        OR address_line2 ~ '[^[:space:]]'
    ),

CONSTRAINT chk_customer_city_not_blank
    CHECK (city ~ '[^[:space:]]'),

CONSTRAINT chk_customer_state_not_blank
    CHECK (state ~ '[^[:space:]]'),

CONSTRAINT chk_customer_postal_code_not_blank
    CHECK (postal_code ~ '[^[:space:]]'),

CONSTRAINT chk_customer_country
    CHECK (
        country COLLATE "C" ~ '^[A-Z]{2}$'
    ),

CONSTRAINT chk_customer_profile_photo_not_blank
    CHECK (
        profile_photo_object_key IS NULL
        OR profile_photo_object_key ~ '[^[:space:]]'
    ),

CONSTRAINT chk_customer_nickname_not_blank
    CHECK (
        nickname IS NULL
        OR nickname ~ '[^[:space:]]'
    ),

CONSTRAINT chk_customer_timestamp_order
    CHECK (
        isfinite(created_at)
        AND isfinite(updated_at)
        AND updated_at >= created_at
    )
);

CREATE UNIQUE INDEX uk_customer_email_lower
    ON customer (LOWER(email));

CREATE TABLE customer_preferences
(
    customer_id                   UUID        NOT NULL,
    marketing_email_enabled       BOOLEAN     NOT NULL,
    non_critical_telegram_enabled BOOLEAN     NOT NULL,
    created_at                    TIMESTAMPTZ NOT NULL,
    updated_at                    TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_customer_preferences
        PRIMARY KEY (customer_id),

    CONSTRAINT fk_customer_preferences_customer
        FOREIGN KEY (customer_id)
            REFERENCES customer (id),

    CONSTRAINT chk_customer_preferences_timestamp_order
        CHECK (
            isfinite(created_at)
                AND isfinite(updated_at)
                AND updated_at >= created_at
            )
);