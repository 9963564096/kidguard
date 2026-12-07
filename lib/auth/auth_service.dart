import 'package:firebase_auth/firebase_auth.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Authentication service for KidGuard
/// Uses persistent Firebase Email & Password sessions for account access.
class AuthService {
  static final AuthService _instance = AuthService._internal();
  factory AuthService() => _instance;
  AuthService._internal();

  final FirebaseAuth _firebaseAuth = FirebaseAuth.instance;
  SharedPreferences? _prefs;

  // In-memory session state (mirrored from persistent storage)
  String? _selectedRole; // 'parent' or 'child'
  bool get isAuthenticated => isEmailPasswordAuthenticated;
  String? get currentUserEmail => _firebaseAuth.currentUser?.email;
  String? get currentUserId => _firebaseAuth.currentUser?.uid;
  String? get selectedRole => _selectedRole;

  bool _isEmailPasswordUser(User? user) =>
      user != null &&
      !user.isAnonymous &&
      user.providerData.any((provider) => provider.providerId == 'password');

  bool get isEmailPasswordAuthenticated =>
      _isEmailPasswordUser(_firebaseAuth.currentUser);

  Future<User> ensureAuthenticatedUser() async {
    await _firebaseAuth.authStateChanges().first;
    final user = _firebaseAuth.currentUser;
    if (!_isEmailPasswordUser(user)) {
      throw StateError('Sign in with an Email & Password account before using KidGuard.');
    }
    return user;
  }

  /// Check initial authentication state and load persisted role
  Future<bool> checkInitialAuth() async {
    _prefs = await SharedPreferences.getInstance();
    _selectedRole = _prefs?.getString('kidguard_role');
    await _firebaseAuth.authStateChanges().first;
    final user = _firebaseAuth.currentUser;
    if (_isEmailPasswordUser(user)) return true;
    if (user != null) await _firebaseAuth.signOut();
    return false;
  }

  /// Sign in with Email and Password
  Future<Map<String, dynamic>> signInWithEmailPassword(String email, String password) async {
    try {
      final credential = await _firebaseAuth.signInWithEmailAndPassword(
        email: email,
        password: password,
      );
      return {
        'success': true, 
        'email': credential.user?.email, 
        'uid': credential.user?.uid
      };
    } on FirebaseAuthException catch (e) {
      return {'success': false, 'error': e.message};
    } catch (e) {
      return {'success': false, 'error': 'An unexpected error occurred'};
    }
  }

  /// Register new account with Email and Password
  Future<Map<String, dynamic>> registerWithEmailPassword(String email, String password) async {
    try {
      final credential = await _firebaseAuth.createUserWithEmailAndPassword(
        email: email,
        password: password,
      );
      return {
        'success': true, 
        'email': credential.user?.email, 
        'uid': credential.user?.uid
      };
    } on FirebaseAuthException catch (e) {
      return {'success': false, 'error': e.message};
    } catch (e) {
      return {'success': false, 'error': 'Registration failed'};
    }
  }

  /// Save chosen device role: 'parent' or 'child'
  void setRole(String role, {bool remember = true}) {
    _selectedRole = role;
    if (remember) {
      _prefs?.setString('kidguard_role', role);
    } else {
      _prefs?.remove('kidguard_role');
    }
  }

  /// Reset role to allow re-selection
  void clearRole() {
    _selectedRole = null;
    _prefs?.remove('kidguard_role');
  }

  /// Sign out
  Future<void> signOut() async {
    await _firebaseAuth.signOut();
    _selectedRole = null;
    _prefs?.remove('kidguard_role');
  }
}
