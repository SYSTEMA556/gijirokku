; Inno Setup 用。管理者権限なしで、自分のユーザーだけにインストールする
#ifndef AppVersion
  #define AppVersion "0.0.0"
#endif

[Setup]
AppId={{6B0F2C0E-5D0B-4E57-9B1B-7B8C2A4E91D3}
AppName=gijirokku
AppVersion={#AppVersion}
AppPublisher=SYSTEMA556
DefaultDirName={localappdata}\Programs\gijirokku
DefaultGroupName=gijirokku
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputBaseFilename=gijirokku-setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
UninstallDisplayIcon={app}\gijirokku.exe

[Languages]
Name: "ja"; MessagesFile: "compiler:Languages\Japanese.isl"

[Tasks]
Name: "desktopicon"; Description: "デスクトップにアイコンを作る"

[InstallDelete]
Type: filesandordirs; Name: "{app}\_internal"

[Files]
Source: "dist\gijirokku\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
Source: "LICENSES.txt"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\議事録（Wordに書く）"; Filename: "{app}\gijirokku.exe"
Name: "{group}\議事録（画面だけで試す）"; Filename: "{app}\gijirokku.exe"; Parameters: "--no-word"
Name: "{group}\マイクの一覧"; Filename: "{app}\gijirokku.exe"; Parameters: "--list"
Name: "{group}\設定と記録のフォルダー"; Filename: "{localappdata}\gijirokku"
Name: "{userdesktop}\議事録（Wordに書く）"; Filename: "{app}\gijirokku.exe"; Tasks: desktopicon

[Dirs]
; 設定と、Word に入らなかった文の置き場所。アンインストールしても消さない
Name: "{localappdata}\gijirokku"; Flags: uninsneveruninstall

[Run]
Filename: "{app}\gijirokku.exe"; Parameters: "--no-word"; Description: "画面だけで試してみる"; Flags: postinstall nowait skipifsilent unchecked
