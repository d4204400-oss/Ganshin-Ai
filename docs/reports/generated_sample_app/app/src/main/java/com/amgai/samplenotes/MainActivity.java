            package com.amgai.samplenotes;

            import android.app.Activity;
            import android.os.Bundle;
            import android.view.View;
            import android.widget.Button;
            import android.widget.EditText;
            import android.widget.TextView;
            import java.util.List;

            public class MainActivity extends Activity {
                private NotesDbHelper db;
                private TextView tvList;
                private EditText etNote;

                @Override
                protected void onCreate(Bundle savedInstanceState) {
                    super.onCreate(savedInstanceState);
                    setContentView(R.layout.activity_main);
                    db = new NotesDbHelper(this);
                    tvList = findViewById(R.id.tvList);
                    etNote = findViewById(R.id.etNote);
                    Button btnAdd = findViewById(R.id.btnAdd);
                    btnAdd.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            String txt = etNote.getText().toString().trim();
                            if (!txt.isEmpty()) {
                                db.addNote(txt);
                                etNote.setText("");
                                refreshList();
                            }
                        }
                    });
                    refreshList();
                }

                private void refreshList() {
                    List<String> items = db.getAllNotes();
StringBuilder sb = new StringBuilder();
for (String s : items) sb.append("• ").append(s).append("\n");
tvList.setText(sb.toString());
                }
            }
