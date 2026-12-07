#define AppVersion "0.7.4.3"
[Setup]
AppId={{779CFD5A-BDEC-4C12-A1CB-2D27CDD0C360}
AppName=LETHE ONE
AppVersion={#AppVersion}
DefaultDirName={autopf}\LETHE ONE
DefaultGroupName=LETHE ONE
OutputDir=..\dist
OutputBaseFilename=LETHE-Setup-{#AppVersion}-x64
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0.17763
PrivilegesRequired=admin
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
SetupIconFile=..\assets\lethe.ico
AppMutex=Local\LETHE-One-GUI,Local\LETHE-One-Deploy,Global\LETHE-One-Action
CloseApplications=no
UninstallDisplayIcon={app}\LETHE.exe
[Languages]
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"
[Tasks]
Name: "desktopicon"; Description: "Создать ярлык на рабочем столе"; GroupDescription: "Ярлыки:"
[Files]
Source: "..\LETHE.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\LETHE.exe.config"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\LETHE-One.ps1"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\settings.json"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\ui-settings.json"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\EMERGENCY-STOP.*"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\scripts\*"; DestDir: "{app}\scripts"; Flags: ignoreversion recursesubdirs
Source: "..\server\*.py"; DestDir: "{app}\server"; Flags: ignoreversion
Source: "..\server\*.sh"; DestDir: "{app}\server"; Flags: ignoreversion
Source: "..\assets\*"; DestDir: "{app}\assets"; Flags: ignoreversion recursesubdirs
Source: "..\engine\*"; DestDir: "{app}\engine"; Flags: ignoreversion recursesubdirs
Source: "..\lib\*.dll"; DestDir: "{app}\lib"; Flags: ignoreversion
Source: "..\licenses\*"; DestDir: "{app}\licenses"; Flags: ignoreversion recursesubdirs
Source: "..\docs\*"; DestDir: "{app}\docs"; Flags: ignoreversion recursesubdirs
[Icons]
Name: "{group}\LETHE ONE"; Filename: "{app}\LETHE.exe"
Name: "{autodesktop}\LETHE ONE"; Filename: "{app}\LETHE.exe"; Tasks: desktopicon
[Code]
function InitializeSetup(): Boolean;
var Release: Cardinal;
begin
  Result := RegQueryDWordValue(HKLM, 'SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full', 'Release', Release) and (Release >= 528040);
  if not Result then MsgBox('Установите .NET Framework 4.8 и повторите установку LETHE.', mbError, MB_OK);
  if Result and FileExists(ExpandConstant('{localappdata}\LETHE-One\runtime\state.json')) then begin
    MsgBox('Сначала отключите VPN и закройте LETHE.', mbError, MB_OK); Result := False;
  end;
end;
function InitializeUninstall(): Boolean;
begin
  Result := not (CheckForMutexes('Local\LETHE-One-GUI') or CheckForMutexes('Global\LETHE-One-Action'));
  Result := Result and not FileExists(ExpandConstant('{localappdata}\LETHE-One\runtime\state.json'));
  if not Result then MsgBox('Отключите VPN и закройте LETHE перед удалением.', mbError, MB_OK);
end;
