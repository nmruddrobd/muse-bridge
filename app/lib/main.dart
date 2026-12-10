/// Muse Bridge — Android app skeleton (Step 2, work in progress).
///
/// Screens in this skeleton:
///   * LoginScreen  — one "Sign in with Google" button
///   * HomeScreen   — server status (sheet found / missing / recreated)
///   * TokensScreen — per-caller tokens: create (label → shown once), revoke
///   * UsageScreen  — who called, when, what happened (Log + Requests tabs)
///   * GuideScreen  — Termux SSH setup guide + "test sshd" button
///
/// The real Google/Sheets/Apps Script wiring lands step by step per
/// docs/ROADMAP.md; widgets below are the UI shell with TODO hooks.
import 'package:flutter/material.dart';

void main() => runApp(const MuseBridgeApp());

class MuseBridgeApp extends StatelessWidget {
  const MuseBridgeApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Muse Bridge',
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF0E9594)),
        useMaterial3: true,
      ),
      home: const LoginScreen(),
    );
  }
}

class LoginScreen extends StatelessWidget {
  const LoginScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.key_outlined, size: 72),
            const SizedBox(height: 16),
            const Text('Muse Bridge', style: TextStyle(fontSize: 28)),
            const SizedBox(height: 8),
            const Text('Your phone. Your server. No one else in between.'),
            const SizedBox(height: 32),
            FilledButton.icon(
              icon: const Icon(Icons.login),
              label: const Text('Sign in with Google'),
              onPressed: () {
                // TODO Step 2: Google sign-in, then server check/setup.
                Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const HomeScreen()),
                );
              },
            ),
          ],
        ),
      ),
    );
  }
}

class HomeScreen extends StatelessWidget {
  const HomeScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Muse Bridge')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          // TODO Step 3: real status from the saved sheet ID check.
          const Card(
            child: ListTile(
              leading: Icon(Icons.cloud_done_outlined),
              title: Text('Your server'),
              subtitle: Text('Status check runs on app start. '
                  'If the sheet was deleted, everything is recreated.'),
            ),
          ),
          const SizedBox(height: 8),
          Card(
            child: ListTile(
              leading: const Icon(Icons.vpn_key_outlined),
              title: const Text('Tokens'),
              subtitle: const Text('One token per caller, each with a name.'),
              onTap: () => Navigator.of(context).push(
                MaterialPageRoute(builder: (_) => const TokensScreen()),
              ),
            ),
          ),
          Card(
            child: ListTile(
              leading: const Icon(Icons.list_alt_outlined),
              title: const Text('Usage'),
              subtitle: const Text('Who used a token, and when.'),
              onTap: () => Navigator.of(context).push(
                MaterialPageRoute(builder: (_) => const UsageScreen()),
              ),
            ),
          ),
          Card(
            child: ListTile(
              leading: const Icon(Icons.terminal_outlined),
              title: const Text('Termux SSH guide'),
              subtitle: const Text('Set up sshd, then test it from here.'),
              onTap: () => Navigator.of(context).push(
                MaterialPageRoute(builder: (_) => const GuideScreen()),
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class TokensScreen extends StatelessWidget {
  const TokensScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Tokens')),
      body: const Center(
        child: Text('TODO Step 2: token list from the Tokens tab.\n'
            'Create: label → secure random token → hash to sheet,\n'
            'plain token shown exactly once.'),
      ),
      floatingActionButton: FloatingActionButton(
        onPressed: null, // TODO Step 2
        child: const Icon(Icons.add),
      ),
    );
  }
}

class UsageScreen extends StatelessWidget {
  const UsageScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Usage')),
      body: const Center(
        child: Text('TODO Step 2: rows from Log + Requests tabs,\n'
            'e.g. "Muse — 13:58 — connection request".'),
      ),
    );
  }
}

class GuideScreen extends StatelessWidget {
  const GuideScreen({super.key});

  static const steps = [
    'Install Termux from a trusted source.',
    'In Termux, run:  pkg install openssh',
    'Add Muse\'s public key to  ~/.ssh/authorized_keys',
    'Start the SSH server:  sshd   (it listens on port 8022)',
    'Come back here and tap "Test sshd".',
  ];

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Termux SSH guide')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          for (var i = 0; i < steps.length; i++)
            ListTile(
              leading: CircleAvatar(child: Text('${i + 1}')),
              title: Text(steps[i]),
            ),
          const SizedBox(height: 16),
          FilledButton.icon(
            icon: const Icon(Icons.network_check),
            label: const Text('Test sshd (127.0.0.1:8022)'),
            onPressed: () {
              // TODO Step 2: Socket.connect('127.0.0.1', 8022) and
              // read the "SSH-2.0-..." banner to confirm sshd is up.
            },
          ),
        ],
      ),
    );
  }
}
