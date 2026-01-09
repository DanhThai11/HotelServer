package com.rex.hotel.model;

import com.rex.hotel.enums.AccountStatus;
import com.rex.hotel.enums.AuthProvider;
import com.rex.hotel.enums.Role;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.FieldDefaults;


import java.util.Set;

@Entity
@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
@FieldDefaults(level = AccessLevel.PRIVATE)
public class User {
 @Id
 @GeneratedValue(strategy = GenerationType.UUID)
 String id;

 String username;
 String password;
 String fullName;
 String email;
 String phoneNumber;

 @ElementCollection(fetch = FetchType.EAGER)
 @CollectionTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"))
 @Enumerated(EnumType.STRING)
 Set<Role> roles;

 @Enumerated(EnumType.STRING)
 AccountStatus accountStatus;

 @OneToOne(mappedBy = "user", cascade = CascadeType.ALL, orphanRemoval = true)
 EmailVerificationToken emailVerificationToken;

 @Enumerated(EnumType.STRING)
 AuthProvider provider; // GOOGLE, LOCAL, etc.
}