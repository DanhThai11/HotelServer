package com.rex.hotel.service;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.rex.hotel.dto.request.*;
import com.rex.hotel.dto.response.AuthenticationResponse;
import com.rex.hotel.dto.response.IntrospectResponse;
import com.rex.hotel.enums.AccountStatus;
import com.rex.hotel.enums.AuthProvider;
import com.rex.hotel.enums.Role;
import com.rex.hotel.exception.AppException;
import com.rex.hotel.exception.ErrorCode;
import com.rex.hotel.model.EmailVerificationToken;
import com.rex.hotel.model.RefreshToken;
import com.rex.hotel.model.User;
import com.rex.hotel.repository.EmailVerificationTokenRepository;
import com.rex.hotel.repository.UserRepository;
import com.rex.hotel.repository.httpclient.OutboundIdentityClient;
import com.rex.hotel.repository.httpclient.OutboundUserClient;
import com.rex.hotel.repository.RefreshTokenRepository;
import com.rex.hotel.util.SecurityUtils;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;


@Service
@RequiredArgsConstructor
@FieldDefaults(makeFinal = true,level = AccessLevel.PRIVATE)

public class AuthService {

     UserRepository userRepository;
     EmailVerificationTokenRepository tokenRepository;
     SecurityUtils securityUtils;
     TokenBlacklistService tokenBlacklistService;
     OutboundIdentityClient outboundIdentityClient;
     OutboundUserClient outboundUserClient;
     RefreshTokenRepository refreshTokenRepository;


    @NonFinal
    @Value("${jwt.secret}")
    protected String SECRET_KEY;

    @NonFinal
    @Value("${google.redirect-uri}")
    protected String REDIRECT_URI;

    @NonFinal
    @Value("${google.client-secret}")
    protected String CLIENT_SECRET;

    @NonFinal
    @Value("${google.client-id}")
    protected String CLIENT_ID;

    @NonFinal
    protected final String GRANT_TYPE = "authorization_code";


    public AuthenticationResponse login(AuthenticationRequest request) {
        User user = userRepository.findByUsername(request.getUsername())
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_EXISTED));
        if (user.getAccountStatus() != AccountStatus.ACTIVE) {
            throw new AppException(ErrorCode.EMAIL_NOT_VERIFIED);
        }
        if (user.getProvider() == AuthProvider.GOOGLE) {
            throw new AppException(ErrorCode.INVALID_LOGIN_METHOD);
        }

        PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(10);
        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        }

        var accessToken = generateAccessToken(user);
        var refreshToken = generateRefreshToken(user);
        return AuthenticationResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .authenticated(true)
                .build();
    }

    //oauth2 thuan, ko dung oidc
    public AuthenticationResponse exchangeToken(String code) {
        var response = outboundIdentityClient.exchangeToken(ExchangeTokenRequest.builder()
                        .code(code)
                        .grantType(GRANT_TYPE)
                        .clientId(CLIENT_ID)
                        .clientSecret(CLIENT_SECRET)
                        .redirectUri(REDIRECT_URI)
                .build());

        var userInfo = outboundUserClient.getUserInfo("json", response.getAccessToken());

        Set<Role> roles = new HashSet<>();
        roles.add(Role.USER);

        var user = userRepository.findByUsername(userInfo.getEmail()).orElseGet(
                () -> userRepository.save(User.builder()
                                .email(userInfo.getEmail())
                                .fullName(userInfo.getGivenName() + " " + userInfo.getFamilyName())
                                .username(userInfo.getEmail())
                                .roles(roles)
                                .accountStatus(AccountStatus.ACTIVE)
                                .password("{oauth2}")
                        .build())
        );

        var accessToken = generateAccessToken(user);
        var refreshToken = generateRefreshToken(user);

        return AuthenticationResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .build();
    }


    public IntrospectResponse introspectToken(IntrospectRequest request)
            throws JOSEException, ParseException {
        var token = request.getToken();
        boolean isValid = true;

        try {
            verifyToken(token);
        } catch (AppException e) {
            isValid = false;
        }

        return IntrospectResponse.builder()
                .valid(isValid)
                .build();
    }

    private SignedJWT verifyToken(String token) throws JOSEException, ParseException {
        JWSVerifier verifier = new MACVerifier(SECRET_KEY.getBytes());

        SignedJWT signedJWT = SignedJWT.parse(token);

        Date expiryTime = signedJWT.getJWTClaimsSet().getExpirationTime();

        var rs = signedJWT.verify(verifier);

        if(!(rs && expiryTime.after(new Date())))
            throw new AppException(ErrorCode.UNAUTHENTICATED);

        if(tokenBlacklistService.isBlacklisted(signedJWT.getJWTClaimsSet().getJWTID()))
            throw new AppException(ErrorCode.UNAUTHENTICATED);

    return signedJWT;
    }

    public void logout(LogoutRequest request) throws ParseException, JOSEException {
        var token = verifyToken(request.getToken());

        String jwtID = token.getJWTClaimsSet().getJWTID();
        Date expiryTime = token.getJWTClaimsSet().getExpirationTime();

        var refreshToken = refreshTokenRepository.findByJti(jwtID).orElseThrow(() -> new AppException(ErrorCode.INVALID_TOKEN));
        refreshToken.setIsRevoked(true);
        refreshTokenRepository.save(refreshToken);

        long ttl = (expiryTime.getTime() - System.currentTimeMillis()) / 1000;


        tokenBlacklistService.blacklist(jwtID, ttl);

    }

    public void confirmEmail(String token) {
        EmailVerificationToken verificationToken = tokenRepository.findByToken(token)
                .orElseThrow(() -> new AppException(ErrorCode.INVALID_TOKEN));

        if (verificationToken.getExpiryDate().isBefore(LocalDateTime.now())) {
            throw new AppException(ErrorCode.TOKEN_EXPIRED);
        }

        User user = verificationToken.getUser();
        user.setAccountStatus(AccountStatus.ACTIVE);
        userRepository.save(user);

        tokenRepository.delete(verificationToken); // Xoá token sau khi xác thực
    }

    public void changePassword(ChangePasswordRequest request) {
        String username = securityUtils.getCurrentUsername();
        PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(10);

        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_EXISTED));
        if (user.getProvider() == AuthProvider.GOOGLE) {
            throw new AppException(ErrorCode.OPERATION_NOT_ALLOWED);
        }
        if(!passwordEncoder.matches(request.getOldPassword(), user.getPassword())){
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        }

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        userRepository.save(user);
    }

    public AuthenticationResponse refreshToken(RefreshTokenRequest request) throws ParseException, JOSEException {
        //validate Token
        var signedJWT = verifyToken(request.getRefreshToken());

        var jwtID = signedJWT.getJWTClaimsSet().getJWTID();
        long ttl = (signedJWT.getJWTClaimsSet().getExpirationTime().getTime() - System.currentTimeMillis()) / 1000;

        var user = userRepository.findByUsername(signedJWT.getJWTClaimsSet().getSubject())
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_EXISTED));

        if(!"refresh".equals(signedJWT.getJWTClaimsSet().getStringClaim("type")))
            throw new AppException(ErrorCode.INVALID_TOKEN);

        //Retrieve RefreshToken by Jti
        RefreshToken oldToken = refreshTokenRepository.findByJti(jwtID)
                .orElseThrow(() ->new AppException(ErrorCode.INVALID_TOKEN));
        oldToken.setIsRevoked(true);
        refreshTokenRepository.save(oldToken);

        //Add RefreshToken is revoked to Redis
        tokenBlacklistService.blacklist(jwtID, ttl);

        var token = generateAccessToken(user);
        var refreshToken = generateRefreshToken(user);

        return AuthenticationResponse.builder()
                .accessToken(token)
                .refreshToken(refreshToken)
                .authenticated(true)
                .build();
    }

    public String generateAccessToken(User user) {
        JWSHeader header = new JWSHeader(JWSAlgorithm.HS512);

        JWTClaimsSet jwtClaimsSet = new JWTClaimsSet.Builder()
                .subject(user.getUsername())
                .issuer("danhthai")
                .expirationTime(new Date(Instant.now().plus(1, ChronoUnit.HOURS).toEpochMilli()))
                .issueTime(new Date())
                .jwtID(UUID.randomUUID().toString())
                .claim("scope", buildScope(user))
                .build();

        Payload payload = new Payload(jwtClaimsSet.toJSONObject());

        JWSObject jwsObject = new JWSObject(header, payload);

        try {
            jwsObject.sign(new MACSigner(SECRET_KEY.getBytes(StandardCharsets.UTF_8)));
            return jwsObject.serialize();
        } catch (JOSEException e) {
            throw new RuntimeException(e);
        }
    }

    public String generateRefreshToken(User user) {
        String jti = UUID.randomUUID().toString();

        JWSHeader header = new JWSHeader(JWSAlgorithm.HS512);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(user.getUsername())
                .issuer("danhthai")
                .expirationTime(new Date(Instant.now().plus(10, ChronoUnit.DAYS).toEpochMilli()))
                .issueTime(new Date())
                .jwtID(jti)
                .claim("type", "refresh")
                .build();

        JWSObject jwsObject = new JWSObject(header, new Payload(claims.toJSONObject()));

        try {
            jwsObject.sign(new MACSigner(SECRET_KEY.getBytes(StandardCharsets.UTF_8)));
            RefreshToken token = RefreshToken.builder()
                    .jti(jti)
                    .expiredAt(claims.getExpirationTime().toInstant())
                    .isRevoked(false)
                    .user(user)
                    .build();
            refreshTokenRepository.save(token);
            return jwsObject.serialize();
        } catch (JOSEException e) {
            throw new RuntimeException(e);
        }
    }

    private String buildScope(User user) {
        StringJoiner stringJoiner = new StringJoiner(" ");
        if (!CollectionUtils.isEmpty(user.getRoles())) {
            user.getRoles().forEach(role -> stringJoiner.add(role.name()));
        }
        return stringJoiner.toString();
    }

}