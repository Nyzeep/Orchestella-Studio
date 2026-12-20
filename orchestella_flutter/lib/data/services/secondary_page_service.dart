import 'package:flutter/services.dart';

/// Transient actions shared by the detail, compatibility and settings pages.
/// Keep them out of workspace snapshots and command history.
const secondaryPages = MethodChannel('orchestella/secondary_pages/v1');
