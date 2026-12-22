package com.massmailer.web;

import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Self-contained RFC 3851 {@code multipart/signed} S/MIME signer for MassMailer when
 * S/MIME signing is enabled.
 */
class CampaignSmimeSigner {
    private static final Logger LOG = LoggerFactory.getLogger(CampaignSmimeSigner.class);

    private final Provider bouncyCastleProvider = new BouncyCastleProvider();
    private final PrivateKey signingKey;
    private final X509Certificate signingCertificate;
    private final List<X509Certificate> certificateChain;

    CampaignSmimeSigner(String keystorePath, String keystoreAlias, String keystorePassword) {
        char[] password = keystorePassword == null ? new char[0] : keystorePassword.toCharArray();
        try (InputStream in = new BufferedInputStream(new FileInputStream(keystorePath))) {
            KeyStore ks = KeyStore.getInstance("JKS");
            ks.load(in, password);
            PrivateKey key = (PrivateKey) ks.getKey(keystoreAlias, password);
            if (key == null) {
                throw new IllegalStateException("No private key found for alias " + keystoreAlias);
            }
            Certificate[] chain = ks.getCertificateChain(keystoreAlias);
            if (chain == null || chain.length == 0) {
                throw new IllegalStateException("No certificate chain found for alias " + keystoreAlias);
            }
            List<X509Certificate> resolvedChain = new ArrayList<>();
            for (Certificate cert : chain) {
                resolvedChain.add((X509Certificate) cert);
            }
            this.signingKey = key;
            this.certificateChain = resolvedChain;
            this.signingCertificate = resolvedChain.get(0);
            LOG.info("Loaded MassMailer S/MIME signing certificate alias={} subject={}",
                    keystoreAlias, signingCertificate.getSubjectX500Principal());
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to load S/MIME signing keystore from " + keystorePath, ex);
        }
    }

    void signInPlace(MimeMessage message) throws Exception {
        MimeBodyPart contentPart = new MimeBodyPart();
        contentPart.setDataHandler(message.getDataHandler());

        byte[] canonicalBytes = canonicalize(contentPart);
        byte[] signatureDer = sign(canonicalBytes);

        MimeBodyPart signaturePart = new MimeBodyPart();
        String signatureContentType = "application/pkcs7-signature; name=smime.p7s; smime-type=signed-data";
        signaturePart.setContent(signatureDer, signatureContentType);
        signaturePart.setHeader("Content-Type", signatureContentType);
        signaturePart.setHeader("Content-Transfer-Encoding", "base64");
        signaturePart.setHeader("Content-Disposition", "attachment; filename=\"smime.p7s\"");

        MimeMultipart signedMultipart = new MimeMultipart();
        signedMultipart.setSubType("signed");
        signedMultipart.addBodyPart(contentPart);
        signedMultipart.addBodyPart(signaturePart);

        ContentType contentType = new ContentType(signedMultipart.getContentType());
        contentType.setParameter("protocol", "application/pkcs7-signature");
        contentType.setParameter("micalg", "sha-256");

        message.setContent(signedMultipart, contentType.toString());
        message.saveChanges();
    }

    private static byte[] canonicalize(MimeBodyPart part) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        part.writeTo(out);
        byte[] data = out.toByteArray();
        ByteArrayOutputStream crlf = new ByteArrayOutputStream(data.length + 16);
        for (int i = 0; i < data.length; i++) {
            byte b = data[i];
            if (b == '\n' && (i == 0 || data[i - 1] != '\r')) {
                crlf.write('\r');
            }
            crlf.write(b);
        }
        return crlf.toByteArray();
    }

    private byte[] sign(byte[] content) throws Exception {
        JcaCertStore certs = new JcaCertStore(certificateChain);
        ContentSigner contentSigner = new JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(bouncyCastleProvider)
                .build(signingKey);
        CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
        generator.addSignerInfoGenerator(
                new JcaSignerInfoGeneratorBuilder(
                        new JcaDigestCalculatorProviderBuilder().setProvider(bouncyCastleProvider).build())
                        .build(contentSigner, signingCertificate));
        generator.addCertificates(certs);
        CMSSignedData signedData = generator.generate(new CMSProcessableByteArray(content), false);
        return signedData.getEncoded();
    }
}

