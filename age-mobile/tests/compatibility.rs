//! Files written by the age version of earlier releases must stay readable after an upgrade.

use age_mobile::{decrypt_bytes, encrypt_bytes, identity_to_recipient};

const TEXT: &[u8] = b"senha\nlogin: ana\n";

const X25519: &str = include_str!("fixtures/x25519");
const SSH_ED25519: &str = include_str!("fixtures/ssh_ed25519");
const SSH_RSA: &str = include_str!("fixtures/ssh_rsa");

fn open(file: &[u8], identity: &str) -> Vec<u8> {
    decrypt_bytes(file.to_vec(), vec![identity.to_string()], None).unwrap()
}

#[test]
fn reads_files_from_age_0_10() {
    assert_eq!(open(include_bytes!("fixtures/x25519.age"), X25519), TEXT);
    assert_eq!(open(include_bytes!("fixtures/ssh_ed25519.age"), SSH_ED25519), TEXT);
    assert_eq!(open(include_bytes!("fixtures/ssh_rsa.age"), SSH_RSA), TEXT);
}

#[test]
fn reads_a_passphrase_file_from_age_0_10() {
    let file = include_bytes!("fixtures/passphrase.age").to_vec();
    let opened = decrypt_bytes(file, vec![], Some("correct horse".to_string())).unwrap();
    assert_eq!(opened, TEXT);
}

#[test]
fn every_recipient_of_a_mixed_file_can_open_it() {
    let recipients = vec![
        identity_to_recipient(X25519.to_string()).unwrap(),
        include_str!("fixtures/ssh_ed25519.pub").to_string(),
        include_str!("fixtures/ssh_rsa.pub").to_string(),
    ];
    let file = encrypt_bytes(TEXT.to_vec(), recipients, true).unwrap();
    for identity in [X25519, SSH_ED25519, SSH_RSA] {
        assert_eq!(open(&file, identity), TEXT);
    }
}
